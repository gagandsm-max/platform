package com.platform.core.telemetry.read;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.ingestion.typed.CanonicalTypedObservation;
import com.platform.core.ingestion.typed.TypedEvidenceDecoder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Historical typed evidence reader, sharing the existing bounded HTTP subscriber. No health verdict. */
@Component
public class ClickHouseTypedEvidenceReader {
    private final String baseUrl,auth;
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final Duration timeout;
    private static final DateTimeFormatter TS=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSSSS").withZone(ZoneOffset.UTC);
    @Autowired
    public ClickHouseTypedEvidenceReader(@Value("${platform.clickhouse.host:clickhouse}") String host,
            @Value("${platform.clickhouse.port:8123}") int port,
            @Value("${platform.clickhouse.user:platform_app}") String user,
            @Value("${platform.clickhouse.password:platform_dev_ch_password_change_in_prod}") String password,ObjectMapper mapper) {
        this("http://"+host+":"+port,"Basic "+Base64.getEncoder().encodeToString((user+":"+password).getBytes(StandardCharsets.UTF_8)),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),mapper,Duration.ofSeconds(5));
    }
    ClickHouseTypedEvidenceReader(String baseUrl,String auth,HttpClient client,ObjectMapper mapper,Duration timeout) {
        this.baseUrl=baseUrl;this.auth=auth;this.client=client;this.mapper=mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);this.timeout=timeout;
    }
    public List<CanonicalTypedObservation> read(TypedEvidenceQuery query) {
        String view=switch(query.family()) {case ICMP -> "icmp_observation";case FLOW -> "flow_evidence";case SYSLOG -> "syslog_event";};
        String sql="SELECT tenant_id,entity_id,sensor_id,sequence_id,ts,record_type,source_protocol,quality,status,payload_json FROM platform."+view
                +" WHERE tenant_id={tenant_id:UUID} AND entity_id={entity_id:UUID} AND ts>=toDateTime64({from_ts:String},9,'UTC')"
                +" AND ts<toDateTime64({to_ts:String},9,'UTC') ORDER BY ts DESC,sensor_id DESC,sequence_id DESC LIMIT {row_limit:UInt32} FORMAT JSONEachRow";
        String uri=baseUrl+"/?param_tenant_id="+query.tenantId()+"&param_entity_id="+query.entityId()+"&param_from_ts="+enc(TS.format(query.fromInclusive()))
                +"&param_to_ts="+enc(TS.format(query.toExclusive()))+"&param_row_limit="+query.limit()+"&max_execution_time=4";
        var request=HttpRequest.newBuilder(URI.create(uri)).header("Authorization",auth).header("Content-Type","text/plain; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(sql)).build();
        var future=client.sendAsync(request,ClickHouseMetricObservationReader.boundedStringHandler(2*1024*1024));
        try {
            var response=future.get(timeout.toNanos(),TimeUnit.NANOSECONDS);
            if(response.statusCode()!=200 || response.headers().firstValue("X-ClickHouse-Exception-Code").filter(v->!v.equals("0")).isPresent())throw unavailable();
            return parse(response.body(),query);
        } catch(InterruptedException e) {Thread.currentThread().interrupt();future.cancel(true);throw unavailable();}
        catch(Exception e) {future.cancel(true);if(e instanceof DomainException d)throw d;throw unavailable();}
    }
    List<CanonicalTypedObservation> parse(String body,TypedEvidenceQuery query) {
        List<CanonicalTypedObservation> result=new ArrayList<>();var seen=new HashSet<String>();var decoder=new TypedEvidenceDecoder(mapper);
        try {
            for(String line:body.split("\\R")) {
                if(line.isBlank())continue;if(result.size()>=query.limit())throw new IllegalArgumentException("Excess typed rows");
                final com.fasterxml.jackson.databind.JsonNode row;
                try(var parser=mapper.createParser(line)) {
                    row=mapper.readTree(parser);
                    if(parser.nextToken()!=null)throw new IllegalArgumentException("Trailing typed read data");
                }
                Instant timestamp=LocalDateTime.parse(row.path("ts").asText(),TS).toInstant(ZoneOffset.UTC);
                var obs=new CanonicalTypedObservation(CanonicalTypedObservation.KIND,1,row.path("tenant_id").asText(),row.path("sensor_id").asText(),row.path("entity_id").asText(),
                        row.path("sequence_id").asText(),timestamp,row.path("record_type").asText(),row.path("source_protocol").asText(),row.path("quality").asText(),row.path("status").asText(),row.path("payload_json").asText());
                if(!query.tenantId().toString().equals(obs.tenantId()) || !query.entityId().toString().equals(obs.entityId()) || timestamp.isBefore(query.fromInclusive()) || !timestamp.isBefore(query.toExclusive())
                        || !seen.add(obs.sequenceId()))throw new IllegalArgumentException("Typed read scope or identity mismatch");
                String expectedTopic=switch(query.family()){case ICMP->"telemetry.event.v1";case FLOW->"telemetry.flow.v1";case SYSLOG->"telemetry.log.v1";};
                if(!expectedTopic.equals(obs.topic()))throw new IllegalArgumentException("Typed read family mismatch");
                decoder.validateStored(obs);result.add(obs);
            }
            return List.copyOf(result);
        } catch(Exception e) {throw new DomainException("DATA_INTEGRITY_ERROR","Telemetry store returned invalid typed evidence");}
    }
    private static String enc(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
    private static DomainException unavailable(){return new DomainException("TELEMETRY_STORE_UNAVAILABLE","Typed telemetry store unavailable");}
}
