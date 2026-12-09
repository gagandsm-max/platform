package com.platform.core.domain.onboarding;
import com.platform.core.persistence.OnboardingRepository;
import com.platform.core.domain.DomainException;
import org.springframework.beans.factory.ObjectProvider;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class ProvisioningPreflightServiceTest {
 private final UUID tenant=UUID.randomUUID(),id=UUID.randomUUID(),entity=UUID.randomUUID();
 private final OnboardingRepository onboarding=mock(OnboardingRepository.class);
 private final ProvisioningRepository repository=mock(ProvisioningRepository.class);
 @SuppressWarnings("unchecked") private final ObjectProvider<ProvisioningAuthority> providers=mock(ObjectProvider.class);
 private final ProvisioningAuthority authority=mock(ProvisioningAuthority.class);
 private final ProvisioningPreflightService service=new ProvisioningPreflightService(onboarding,repository,providers);
 private final ProvisioningAuthority.Selection selection=new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor-1",null);
 private OnboardingCandidate candidate(){return new OnboardingCandidate(id,tenant,"NETWORK_DISCOVERY","serial:1","key",UUID.randomUUID(),"192.0.2.1",entity,"PROVISIONING","NONE","router",null,null,2,Instant.now(),Instant.now());}
 private ProvisioningPreflightService.Request input(){return new ProvisioningPreflightService.Request(2,"Approve actual monitoring",selection);}
 private ProvisioningAuthority.Reservation verified(){return new ProvisioningAuthority.Reservation(tenant,entity,"sensor-1",3,Arrays.stream(ProvisioningAuthority.Requirement.values()).map(r->new ProvisioningAuthority.Evidence(tenant,entity,r,"immutable-authority-ref:"+r,Instant.now().plusSeconds(60))).toList());}
 @BeforeEach void setup(){when(repository.now()).thenAnswer(i->Instant.now());when(onboarding.find(tenant,id,true)).thenReturn(Optional.of(candidate()));when(repository.hash(id,input())).thenReturn("hash");}
 @Test void absentAuthorityPersistsBlockerWithoutActivating(){var result=service.activate(tenant,id,input(),"key","reviewer");assertEquals("PREFLIGHT",result.state());assertEquals(List.of("PROVISIONING_AUTHORITY_UNAVAILABLE"),result.blockers());verify(repository,never()).activate(any(),any(),any());verify(repository).save(eq(tenant),any(),any(),eq("key"),eq("hash"),eq("reviewer"),eq(result),isNull());}
 @Test void incompleteProductionAuthorityPersistsExactBlockersWithoutStagingOrInstallation(){
  when(providers.getIfUnique()).thenReturn(authority);
  doThrow(new ProvisioningAuthority.Blocked(List.of(ProvisioningAuthority.Requirement.ENTITLEMENT,ProvisioningAuthority.Requirement.SENSOR_CAPACITY))).when(authority).inspect(any(),any());
  var result=service.activate(tenant,id,input(),"key","reviewer");
  assertEquals("PREFLIGHT",result.state());assertEquals(List.of("PREFLIGHT_ENTITLEMENT_UNVERIFIED","PREFLIGHT_SENSOR_CAPACITY_UNVERIFIED"),result.blockers());
  verify(repository,never()).stageEntity(any());verify(repository,never()).activate(any(),any(),any());verify(authority,never()).install(any(),any(),any());
  verify(repository).save(eq(tenant),any(),any(),eq("key"),eq("hash"),eq("reviewer"),eq(result),isNull());
 }
 @Test void allPrerequisitesInstallActualPlanBeforeAtomicActivation(){when(providers.getIfUnique()).thenReturn(authority);var proof=verified();when(authority.inspect(any(),eq(selection))).thenReturn(proof);var result=service.activate(tenant,id,input(),"key","reviewer");assertEquals("ACTIVE",result.state());assertEquals(3,result.candidateRevision());var order=inOrder(authority,repository);order.verify(authority).inspect(any(),eq(selection));order.verify(repository).stageEntity(any());order.verify(authority).install(any(),eq(selection),eq(proof));order.verify(repository).activate(any(),eq(selection),eq(proof));order.verify(repository).save(any(),any(),any(),any(),any(),any(),eq(result),eq(proof));}
 @Test void everyMissingRequirementDeniesIncludingLicenceStorageCapacityCredentialsAndSensor(){for(var required:ProvisioningAuthority.Requirement.values()){var proof=verified();var incomplete=new ProvisioningAuthority.Reservation(tenant,entity,"sensor-1",3,proof.evidence().stream().filter(e->e.requirement()!=required).toList());assertEquals(List.of("PREFLIGHT_"+required+"_UNVERIFIED"),ProvisioningPreflightService.validateReservation(candidate(),selection,incomplete,Instant.now()));}}
 @Test void crossTenantAndCrossEntityEvidenceCannotAuthorize(){var proof=verified();for(var wrong:List.of(new ProvisioningAuthority.Reservation(UUID.randomUUID(),entity,"sensor-1",3,proof.evidence()),new ProvisioningAuthority.Reservation(tenant,UUID.randomUUID(),"sensor-1",3,proof.evidence()),new ProvisioningAuthority.Reservation(tenant,entity,"foreign",3,proof.evidence())))assertEquals(List.of("PROVISIONING_AUTHORITY_INCONSISTENT"),ProvisioningPreflightService.validateReservation(candidate(),selection,wrong,Instant.now()));}
 @Test void expiredAndDuplicateEvidenceDoNotBecomeVerified(){var proof=verified();var expired=proof.evidence().stream().map(e->new ProvisioningAuthority.Evidence(tenant,entity,e.requirement(),e.reference(),Instant.now().minusSeconds(1))).toList();assertEquals(8,ProvisioningPreflightService.validateReservation(candidate(),selection,new ProvisioningAuthority.Reservation(tenant,entity,"sensor-1",3,expired),Instant.now()).size());var duplicate=new ArrayList<>(proof.evidence());duplicate.add(proof.evidence().getFirst());assertFalse(ProvisioningPreflightService.validateReservation(candidate(),selection,new ProvisioningAuthority.Reservation(tenant,entity,"sensor-1",3,duplicate),Instant.now()).isEmpty());}
 @Test void incompleteProofNeverInvokesInstall(){when(providers.getIfUnique()).thenReturn(authority);when(authority.inspect(any(),any())).thenReturn(new ProvisioningAuthority.Reservation(tenant,entity,"sensor-1",3,List.of()));assertEquals("PREFLIGHT",service.activate(tenant,id,input(),"key","reviewer").state());verify(authority,never()).install(any(),any(),any());}
 @Test void staleRevisionAndUnknownTenantFailBeforeAuthority(){var stale=new ProvisioningPreflightService.Request(1,"reason",selection);assertEquals("STALE_VERSION",assertThrows(DomainException.class,()->service.activate(tenant,id,stale,"key","reviewer")).getCode());assertEquals("RESOURCE_NOT_FOUND",assertThrows(DomainException.class,()->service.activate(UUID.randomUUID(),id,input(),"key","reviewer")).getCode());verifyNoInteractions(authority);}
 @Test void replayUsesExactDurableReceipt(){var result=new ProvisioningPreflightService.Result(UUID.randomUUID(),id,2,"PREFLIGHT",List.of("PROVISIONING_AUTHORITY_UNAVAILABLE"));when(repository.find(tenant,"key")).thenReturn(Optional.of(new ProvisioningRepository.Saved("hash",result)));assertEquals(result,service.activate(tenant,id,input(),"key","reviewer"));verify(onboarding,never()).find(any(),any(),anyBoolean());}
 @Test void inconsistentReplayFails(){when(repository.find(tenant,"key")).thenReturn(Optional.of(new ProvisioningRepository.Saved("foreign",new ProvisioningPreflightService.Result(UUID.randomUUID(),id,2,"PREFLIGHT",List.of()))));assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(DomainException.class,()->service.activate(tenant,id,input(),"key","reviewer")).getCode());}
 @Test void installationFailureRollsBackUncommittedStagingThroughActualSpringInterceptor(){transactionalFailure(true);}
 @Test void physicalVerificationFailureRollsBackUncommittedStagingThroughActualSpringInterceptor(){transactionalFailure(false);}
 void transactionalFailure(boolean installFails){
  when(providers.getIfUnique()).thenReturn(authority);when(authority.inspect(any(),any())).thenReturn(verified());
  var tx=new FixtureTransactionManager();
  doAnswer(call->{assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());tx.staged=true;return null;}).when(repository).stageEntity(any());
  if(installFails)doThrow(new DomainException("PREFLIGHT_ASSIGNMENT_UNVERIFIED","install failed")).when(authority).install(any(),any(),any());
  else doThrow(new DomainException("PREFLIGHT_ASSIGNMENT_UNVERIFIED","physical verification failed")).when(repository).activate(any(),any(),any());
  var proxy=new org.springframework.aop.framework.ProxyFactory(service);
  proxy.setProxyTargetClass(true);
  var interceptor=new org.springframework.transaction.interceptor.TransactionInterceptor(tx,new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource());
  var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();beans.registerSingleton("transactionManager",tx);interceptor.setBeanFactory(beans);proxy.addAdvice(interceptor);
  var advised=(ProvisioningPreflightService)proxy.getProxy();
  assertThrows(DomainException.class,()->advised.activate(tenant,id,input(),"key","reviewer"));
  assertFalse(tx.staged);assertEquals(1,tx.rolledBack);assertEquals(0,tx.committed);if(installFails)verify(repository,never()).activate(any(),any(),any());verify(repository,never()).save(any(),any(),any(),any(),any(),any(),any(),any());
 }
 static class FixtureTransactionManager extends org.springframework.transaction.support.AbstractPlatformTransactionManager {
  boolean staged;int rolledBack,committed;
  protected Object doGetTransaction(){return new Object();}
  protected void doBegin(Object transaction,org.springframework.transaction.TransactionDefinition definition){}
  protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status){committed++;}
  protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status){staged=false;rolledBack++;}
 }
 @Test void databaseExpiryControlsAdmissionEvenWhenJvmEvidenceAppearsFresh(){
  when(providers.getIfUnique()).thenReturn(authority);when(authority.inspect(any(),any())).thenReturn(verified());
  when(repository.now()).thenReturn(Instant.parse("2199-01-01T00:00:00Z"));
  var result=service.activate(tenant,id,input(),"db-clock-key","reviewer");
  assertEquals("PREFLIGHT",result.state());assertEquals(8,result.blockers().size());verify(authority,never()).install(any(),any(),any());verify(repository,never()).stageEntity(any());
 }

}
