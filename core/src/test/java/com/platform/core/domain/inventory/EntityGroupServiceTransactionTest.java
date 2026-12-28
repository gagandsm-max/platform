package com.platform.core.domain.inventory;

import com.platform.core.persistence.EntityGroupRepository;
import com.platform.core.domain.tenant.TenantService;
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

class EntityGroupServiceTransactionTest {
    @Test
    void writesUseDatabaseTransactionWhenKafkaTransactionsExist() {
        RecordingTransactionManager database = new RecordingTransactionManager();
        RecordingTransactionManager kafka = new RecordingTransactionManager();
        EntityGroupRepository repository = mock(EntityGroupRepository.class);
        UUID tenantId = UUID.randomUUID();
        TenantService tenants = mock(TenantService.class);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("transactionManager", database);
            context.getBeanFactory().registerSingleton("kafkaTransactionManager", kafka);
            context.registerBean(EntityGroupService.class, () -> new EntityGroupService(repository, tenants));
            context.register(Transactions.class);
            context.refresh();
            EntityGroupService s = context.getBean(EntityGroupService.class);

            EntityGroup created = s.create(tenantId, null, "test", null);
            verify(repository).insert(created);
            assertEquals(1, database.commits);

        UUID id = created.groupId();
        when(repository.findByTenantAndId(tenantId, id)).thenReturn(Optional.of(created));
        var updated = s.update(tenantId, id, null, false, "updated", null);
        verify(repository).update(updated);
        assertEquals(2, database.commits);

        doThrow(new IllegalStateException("update failed")).when(repository).update(any());
        assertThrows(IllegalStateException.class, () -> s.update(tenantId, id, null, false, "updated", null));
        assertEquals(1, database.rollbacks);

            doThrow(new IllegalStateException("insert failed")).when(repository).insert(any());
            assertThrows(IllegalStateException.class, () -> s.create(tenantId, null, "test", null));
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
