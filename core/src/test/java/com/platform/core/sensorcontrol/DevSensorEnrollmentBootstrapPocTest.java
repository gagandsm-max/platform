package com.platform.core.sensorcontrol;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import java.io.InputStream;
import java.nio.file.*;
import java.security.cert.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DevSensorEnrollmentBootstrapPocTest {
 @TempDir Path directory;
 static final UUID TENANT=UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
 static final Instant NOW=Instant.parse("2026-12-14T08:00:00Z");
 final SensorControlRepository repository=mock(SensorControlRepository.class);
 final SensorControlService service=mock(SensorControlService.class);
 final Map<String,SensorPrincipal> principals=new HashMap<>();
 final Map<String,SensorCertificateCredential> credentials=new HashMap<>();

 void setup() throws Exception {
  when(repository.findPrincipalById(anyString())).thenAnswer(i->Optional.ofNullable(principals.get(i.getArgument(0))));
  when(repository.findCredentialByFingerprint(anyString())).thenAnswer(i->Optional.ofNullable(credentials.get(i.getArgument(0))));
  when(repository.listActiveCredentialsForSensor(any(),anyString())).thenAnswer(i->credentials.values().stream().filter(c->c.sensorId().equals(i.getArgument(1))).toList());
  when(service.enrollSensor(anyString(),any(),isNull(),any(),eq(false))).thenAnswer(i->{
   SensorPrincipal p=new SensorPrincipal(i.getArgument(0),i.getArgument(1),null,i.getArgument(3),SensorLifecycleStatus.ACTIVE,false,NOW,NOW);principals.put(p.sensorId(),p);return p;
  });
  when(service.bindCertificate(anyString(),any())).thenAnswer(i->{
   X509Certificate c=i.getArgument(1);String fp=CertificateFingerprints.sha256DerHex(c);
   SensorCertificateCredential row=new SensorCertificateCredential(UUID.randomUUID(),TENANT,i.getArgument(0),fp,null,"1","CN=Synthetic",null,NOW,NOW.plusSeconds(86400),SensorCredentialStatus.ACTIVE,NOW,null,NOW,NOW);
   credentials.put(fp,row);return row;
  });
 }
 void runBootstrapTwice() throws Exception {
  // Mock only certificate parsing: marker bytes distinguish identities without
  // committing private keys or depending on openssl. This is orchestration,
  // not a TLS/certificate-validity or PostgreSQL integration test.
  CertificateFactory factory=mock(CertificateFactory.class);
  when(factory.generateCertificate(any(InputStream.class))).thenAnswer(i->{
   byte[] marker=((InputStream)i.getArgument(0)).readAllBytes();
   X509Certificate cert=mock(X509Certificate.class);when(cert.getEncoded()).thenReturn(marker);return cert;
  });
  try(var mocked=mockStatic(CertificateFactory.class)) {
   mocked.when(()->CertificateFactory.getInstance("X.509")).thenReturn(factory);
   var bootstrap=new DevSensorEnrollmentBootstrap(service,repository,directory.toString());
   bootstrap.run(new DefaultApplicationArguments());bootstrap.run(new DefaultApplicationArguments());
  }
 }
 void marker(String file,String identity) throws Exception {Files.writeString(directory.resolve(file),identity);}
 @Test void primaryIdentitiesStillEnrollAndMissingSecondaryIsNotInvented() throws Exception {
  setup();marker("sensor-net.crt","primary-network");marker("sensor-infra.crt","primary-infra");runBootstrapTwice();
  verify(service,times(1)).enrollSensor("sensor-net-01",TENANT,null,SensorRole.NETWORK,false);
  verify(service,times(1)).enrollSensor("sensor-infra-01",TENANT,null,SensorRole.INFRASTRUCTURE,false);
  verify(service,never()).enrollSensor(eq("sensor-net-02"),any(),any(),any(),anyBoolean());
  assertEquals(2,principals.size());assertEquals(2,credentials.size());
 }
 @Test void secondaryUsesItsOwnCertificateAndDoesNotDuplicateOnRestart() throws Exception {
  setup();marker("sensor-net.crt","primary-network");marker("sensor-infra.crt","primary-infra");marker("sensor-net-02.crt","secondary-network");runBootstrapTwice();
  verify(service,times(1)).enrollSensor("sensor-net-01",TENANT,null,SensorRole.NETWORK,false);
  verify(service,times(1)).enrollSensor("sensor-infra-01",TENANT,null,SensorRole.INFRASTRUCTURE,false);
  verify(service,times(1)).enrollSensor("sensor-net-02",TENANT,null,SensorRole.NETWORK,false);
  verify(service,times(1)).bindCertificate(eq("sensor-net-02"),any());
  verify(service,never()).rotateCertificate(anyString(),any());
  assertEquals(3,principals.size());assertEquals(3,credentials.size());
  assertEquals(Set.of("sensor-net-01","sensor-infra-01","sensor-net-02"),new HashSet<>(credentials.values().stream().map(SensorCertificateCredential::sensorId).toList()));
 }
}
