package com.platform.core.domain.tenant;

import com.platform.core.persistence.TenantRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TenantServiceTransactionTest {
    @Test
    void writesUseDatabaseTransactionWhenKafkaTransactionsExist() {
        RecordingTransactionManager database = new RecordingTransactionManager();
        RecordingTransactionManager kafka = new RecordingTransactionManager();
        TenantRepository repository = mock(TenantRepository.class);
        
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("transactionManager", database);
            context.getBeanFactory().registerSingleton("kafkaTransactionManager", kafka);
            context.registerBean(TenantService.class, () -> new TenantService(repository));
            context.register(Transactions.class);
            context.refresh();
            TenantService s = context.getBean(TenantService.class);

            Tenant created = s.create("test", null, null, null);
            verify(repository).insert(created);
            assertEquals(1, database.commits);

        UUID id = created.tenantId();
        when(repository.findById(id)).thenReturn(Optional.of(created));
        var updated = s.update(id, "updated", null, null, null);
        verify(repository).update(updated);
        assertEquals(2, database.commits);

        doThrow(new IllegalStateException("update failed")).when(repository).update(any());
        assertThrows(IllegalStateException.class, () -> s.update(id, "updated", null, null, null));
        assertEquals(1, database.rollbacks);

            doThrow(new IllegalStateException("insert failed")).when(repository).insert(any());
            assertThrows(IllegalStateException.class, () -> s.create("test", null, null, null));
            assertEquals(2, database.rollbacks);
            assertEquals(2, database.commits);
            assertEquals(0, kafka.begins);
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class Transactions {
    }

    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {
        int begins;
        int commits;
        int rollbacks;

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            begins++;
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            commits++;
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            rollbacks++;
        }
    }
}
