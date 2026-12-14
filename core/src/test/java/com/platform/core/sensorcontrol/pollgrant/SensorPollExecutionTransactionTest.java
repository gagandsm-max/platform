package com.platform.core.sensorcontrol.pollgrant;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
/** Verifies the real Spring rollback boundary; actual PostgreSQL rollback remains its controlled fixture gate. */
class SensorPollExecutionTransactionTest {
 @Test void failedBindingAfterIssuanceRollsBackOwningClaimTransaction(){
  var fixture=new SensorPollExecutionServiceTest();fixture.setup();var manager=mock(PlatformTransactionManager.class);var transaction=new SimpleTransactionStatus();when(manager.getTransaction(any())).thenReturn(transaction);
  var factory=new ProxyFactory(fixture.service);factory.addAdvice(new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource()));var proxy=(SensorPollExecutionService)factory.getProxy();
  when(fixture.bound.bindIssuedGrant(any(),any(),any(),any())).thenThrow(new IllegalStateException("synthetic binding refusal"));
  assertThrows(IllegalStateException.class,()->proxy.claim(fixture.authority,fixture.input()));verify(fixture.issuer).issue(any());verify(manager).rollback(transaction);verify(manager,never()).commit(any());verify(fixture.leases,never()).insert(any());
 }
}
