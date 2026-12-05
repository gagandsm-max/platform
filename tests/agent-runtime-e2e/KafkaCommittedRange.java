// Test-only finite read_committed observer. Compile with the pinned broker client jars.
import java.time.Duration;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

public final class KafkaCommittedRange {
    static final Duration API = Duration.ofSeconds(10);
    static Properties config(String bootstrap, String isolation) {
        Properties p=new Properties();p.put("bootstrap.servers",bootstrap);
        p.put("isolation.level",isolation);p.put("enable.auto.commit","false");
        p.put("auto.offset.reset","none");p.put("key.deserializer",ByteArrayDeserializer.class.getName());
        p.put("value.deserializer",ByteArrayDeserializer.class.getName());p.put("default.api.timeout.ms","10000");
        p.put("request.timeout.ms","5000");p.put("max.poll.records","500");p.put("fetch.max.bytes","4194304");
        p.put("max.partition.fetch.bytes","1048576");return p;
    }
    static TopicDescription describe(Admin admin,String topic) throws Exception {
        return admin.describeTopics(List.of(topic)).allTopicNames().get(10,TimeUnit.SECONDS).get(topic);
    }
    static List<TopicPartition> partitions(TopicDescription d) {
        if(d.topicId().equals(org.apache.kafka.common.Uuid.ZERO_UUID))throw new IllegalStateException("KAFKA_OBS_TOPIC_ID_UNAVAILABLE");
        List<TopicPartition> result=new ArrayList<>();d.partitions().forEach(p->result.add(new TopicPartition(d.name(),p.partition())));
        result.sort(Comparator.comparingInt(TopicPartition::partition));
        if(result.isEmpty()||result.size()>128)throw new IllegalStateException("KAFKA_OBS_INVALID_INVENTORY");
        for(int i=0;i<result.size();i++)if(result.get(i).partition()!=i)throw new IllegalStateException("KAFKA_OBS_INVALID_INVENTORY");
        return result;
    }
    static String b64(byte[] value){return value==null?"":Base64.getEncoder().encodeToString(value);}
    public static void main(String[] args) throws Exception {
        Thread watchdog=new Thread(()->{try{Thread.sleep(55000);}catch(InterruptedException ignored){}System.err.println("KAFKA_OBS_TIMEOUT_INCOMPLETE");Runtime.getRuntime().halt(2);});watchdog.setDaemon(true);watchdog.start();
        if(args.length!=6)throw new IllegalArgumentException("mode bootstrap topic expectedTopicId lowerVector claim");
        String mode=args[0],bootstrap=args[1],topic=args[2],expected=args[3],claim=args[5];
        if(!topic.matches("[a-zA-Z0-9._-]{1,249}")||!Set.of("snapshot","observe").contains(mode)||!Set.of("presence","settled").contains(claim))throw new IllegalArgumentException("KAFKA_OBS_BAD_REQUEST");
        long deadline=System.nanoTime()+Duration.ofSeconds(45).toNanos();
        try(Admin admin=Admin.create(Map.of("bootstrap.servers",bootstrap,"default.api.timeout.ms","10000","request.timeout.ms","5000"));
            KafkaConsumer<byte[],byte[]> c=new KafkaConsumer<>(config(bootstrap,"read_committed"));
            KafkaConsumer<byte[],byte[]> raw=new KafkaConsumer<>(config(bootstrap,"read_uncommitted"))) {
            TopicDescription before=describe(admin,topic);List<TopicPartition> parts=partitions(before);
            if(!expected.equals("-")&&!expected.equals(before.topicId().toString()))throw new IllegalStateException("KAFKA_OBS_TOPIC_ID_CHANGED");
            Map<TopicPartition,Long> begin=c.beginningOffsets(parts,API),upper=c.endOffsets(parts,API),hw=raw.endOffsets(parts,API),lower=new HashMap<>();
            if(args[4].equals("-"))for(TopicPartition p:parts)lower.put(p,0L);
            else for(String entry:args[4].split(",")) {String[] v=entry.split("=");TopicPartition p=new TopicPartition(topic,Integer.parseInt(v[0]));if(lower.put(p,Long.parseLong(v[1]))!=null)throw new IllegalStateException("KAFKA_OBS_DUPLICATE_PARTITION");}
            if(!lower.keySet().equals(new HashSet<>(parts)))throw new IllegalStateException("KAFKA_OBS_INVENTORY_CHANGED");
            for(TopicPartition p:parts){
                if(mode.equals("snapshot"))lower.put(p,upper.get(p));
                if(lower.get(p)<begin.get(p)||lower.get(p)>upper.get(p))throw new IllegalStateException("KAFKA_OBS_RETENTION_OR_REGRESSION");
                if(claim.equals("settled")&&!upper.get(p).equals(hw.get(p)))throw new IllegalStateException("KAFKA_OBS_UNRESOLVED_TRANSACTION_OR_MOVING_CAPTURE");
            }
            c.assign(parts);for(TopicPartition p:parts)c.seek(p,lower.get(p));
            Map<TopicPartition,Integer> counts=new HashMap<>();parts.forEach(p->counts.put(p,0));
            int total=0;long bytes=0;Set<TopicPartition> completed=new HashSet<>();
            if(mode.equals("observe"))while(completed.size()!=parts.size()) {
                for(TopicPartition p:parts)if(c.position(p,API)>=upper.get(p)){completed.add(p);c.pause(List.of(p));}
                if(completed.size()==parts.size())break;
                if(System.nanoTime()>deadline)throw new IllegalStateException("KAFKA_OBS_TIMEOUT_INCOMPLETE");
                ConsumerRecords<byte[],byte[]> polled=c.poll(Duration.ofMillis(200));
                for(ConsumerRecord<byte[],byte[]> r:polled) {
                    TopicPartition p=new TopicPartition(r.topic(),r.partition());
                    if(!lower.containsKey(p)||r.offset()<lower.get(p))throw new IllegalStateException("KAFKA_OBS_OFFSET_RESET");
                    if(r.offset()>=upper.get(p))continue; // Later arrivals never enter the captured interval.
                    if(r.value()==null)throw new IllegalStateException("KAFKA_OBS_NULL_RECORD");
                    bytes+=r.value().length;if(++total>200000||bytes>67108864||r.value().length>1048576)throw new IllegalStateException("KAFKA_OBS_RESOURCE_BOUND");
                    counts.put(p,counts.get(p)+1);
                    System.out.printf("{\"kind\":\"record\",\"partition\":%d,\"offset\":%d,\"value\":\"%s\",\"key\":\"%s\"}%n",r.partition(),r.offset(),b64(r.value()),b64(r.key()));
                }
            }
            TopicDescription after=describe(admin,topic);List<TopicPartition> afterParts=partitions(after);
            if(!before.topicId().equals(after.topicId())||!parts.equals(afterParts))throw new IllegalStateException("KAFKA_OBS_TOPIC_OR_INVENTORY_CHANGED");
            Map<TopicPartition,Long> afterBegin=c.beginningOffsets(parts,API),afterUpper=c.endOffsets(parts,API),afterHw=raw.endOffsets(parts,API);
            StringJoiner rows=new StringJoiner(",");
            for(TopicPartition p:parts) {
                if(afterBegin.get(p)>lower.get(p)||afterUpper.get(p)<upper.get(p)||afterHw.get(p)<hw.get(p))throw new IllegalStateException("KAFKA_OBS_RETENTION_OR_TRUNCATION");
                rows.add(String.format(Locale.ROOT,"{\"partition\":%d,\"lower\":%d,\"begin\":%d,\"upper\":%d,\"high_watermark\":%d,\"position\":%d,\"after_begin\":%d,\"after_upper\":%d,\"after_high_watermark\":%d,\"count\":%d}",p.partition(),lower.get(p),begin.get(p),upper.get(p),hw.get(p),c.position(p,API),afterBegin.get(p),afterUpper.get(p),afterHw.get(p),counts.get(p)));
            }
            String ids=parts.stream().map(p->Integer.toString(p.partition())).collect(java.util.stream.Collectors.joining(","));
            System.out.printf("{\"kind\":\"complete\",\"mode\":\"%s\",\"topic\":\"%s\",\"topic_id\":\"%s\",\"after_topic_id\":\"%s\",\"after_partitions\":[%s],\"isolation\":\"read_committed\",\"auto_commit\":false,\"atomic_snapshot\":false,\"claim\":\"%s\",\"record_count\":%d,\"partitions\":[%s]}%n",mode,topic,before.topicId(),after.topicId(),ids,claim,total,rows);
        }
    }
}

// Assignment-owned broker qualification producer; never used by product traffic.
class KafkaCommittedRangeFixture {
    static String payload(String metric){return "{\"metricId\":\""+metric+"\",\"agentId\":\"int08-agent\",\"value\":1,\"sequenceId\":\""+UUID.randomUUID()+"\"}";}
    static org.apache.kafka.clients.producer.KafkaProducer<String,String> producer(String bootstrap,String txn) {
        Properties p=new Properties();p.put("bootstrap.servers",bootstrap);p.put("acks","all");p.put("key.serializer","org.apache.kafka.common.serialization.StringSerializer");p.put("value.serializer","org.apache.kafka.common.serialization.StringSerializer");p.put("delivery.timeout.ms","15000");p.put("request.timeout.ms","5000");p.put("max.block.ms","15000");if(txn!=null)p.put("transactional.id",txn);
        return new org.apache.kafka.clients.producer.KafkaProducer<>(p);
    }
    static void send(org.apache.kafka.clients.producer.KafkaProducer<String,String> p,String topic,int part,String metric)throws Exception{p.send(new org.apache.kafka.clients.producer.ProducerRecord<>(topic,part,"fixture",payload(metric))).get(15,TimeUnit.SECONDS);}
    public static void main(String[] a)throws Exception {
        Thread watchdog=new Thread(()->{try{Thread.sleep(180000);}catch(InterruptedException ignored){}System.err.println("FIXTURE_TIMEOUT");Runtime.getRuntime().halt(2);});watchdog.setDaemon(true);watchdog.start();
        String bootstrap=a[0],topic=a[1],mode=a[2];
        if(mode.equals("setup")) {
            try(var p=producer(bootstrap,topic+"-setup")){p.initTransactions();
                for(String metric:List.of("int08.target","int08.aborted","int08.target","int08.target.extra")){
                    p.beginTransaction();send(p,topic,0,metric);if(metric.equals("int08.aborted"))p.abortTransaction();else p.commitTransaction();
                }
            }System.out.println("SETUP_COMMIT_ABORT_COMPLETE");
        } else if(mode.equals("open")) {
            try(var p=producer(bootstrap,topic+"-open")){p.initTransactions();p.beginTransaction();send(p,topic,1,"int08.open_aborted");p.flush();System.out.println("READY");System.out.flush();new java.io.BufferedReader(new java.io.InputStreamReader(System.in)).readLine();p.abortTransaction();}System.out.println("OPEN_ABORT_COMPLETE");
        } else if(mode.equals("after-open")) {
            try(var p=producer(bootstrap,null)){send(p,topic,1,"int08.after_open");}System.out.println("AFTER_OPEN_COMPLETE");
        } else if(mode.equals("continuous")) {
            var stop=new java.util.concurrent.atomic.AtomicBoolean(false);Thread control=new Thread(()->{try{new java.io.BufferedReader(new java.io.InputStreamReader(System.in)).readLine();}catch(Exception ignored){}stop.set(true);});control.setDaemon(true);control.start();
            long deadline=System.nanoTime()+Duration.ofSeconds(120).toNanos();int count=0;
            try(var p=producer(bootstrap,null)){send(p,topic,2,"int08.unrelated");System.out.println("READY");System.out.flush();
                while(!stop.get()&&System.nanoTime()<deadline){send(p,topic,2,"int08.unrelated");count++;Thread.sleep(100);}}
            System.out.println("CONTINUOUS_COMPLETE count="+count);
        } else throw new IllegalArgumentException("fixture mode");
    }
}
