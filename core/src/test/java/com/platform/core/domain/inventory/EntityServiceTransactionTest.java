package com.platform.core.domain.inventory;

import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.EntityAttributeRepository;
import com.platform.core.persistence.EntityIdentifierRepository;
import com.platform.core.persistence.EntityRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.SiteRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class EntityServiceTransactionTest {
    private AnnotationConfigApplicationContext context;
    private RecordingTransactionManager database;
    private RecordingTransactionManager kafka;
    private EntityRepository repository;
    private EntityService service;

    @BeforeEach
    void setUp() {
        database = new RecordingTransactionManager();
        kafka = new RecordingTransactionManager();
        repository = mock(EntityRepository.class);
        context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("transactionManager", database);
        context.getBeanFactory().registerSingleton("kafkaTransactionManager", kafka);
        context.registerBean(EntityService.class, () -> new EntityService(
                repository,
                mock(EntityIdentifierRepository.class),
                mock(EntityAttributeRepository.class),
                mock(MembershipRepository.class),
                mock(SiteRepository.class),
                mock(EntityGroupService.class),
                mock(TagService.class),
                mock(TenantService.class)));
        context.register(Transactions.class);
        context.refresh();
        service = context.getBean(EntityService.class);
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void createsEntityInDatabaseTransactionWhenKafkaTransactionsExist() {
        Entity created = create();
        verify(repository).insert(created);
        assertEquals(1, database.commits);
        assertEquals(0, kafka.begins);
    }

    @Test
    void rollsBackFailedEntityCreation() {
        doThrow(new IllegalStateException("insert failed")).when(repository).insert(any());
        assertThrows(IllegalStateException.class, this::create);
        assertEquals(1, database.rollbacks);
        assertEquals(0, database.commits);
        assertEquals(0, kafka.begins);
    }

    private Entity create() {
        return service.create(UUID.randomUUID(), "NETWORK_DEVICE", "test-device", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, "tester", List.of());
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
