package com.financeos.domain.statement.file;

import com.financeos.core.crypto.EncryptionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A wallet's CSV export is kept (type csv) only when the caller allows it; every other caller still skips it. */
class StatementFileStoreCsvTest {

    private final UUID user = UUID.randomUUID();
    private StatementFileRepository repo;
    private StatementFileStore store;
    private final byte[] csv = "Date,Details,Amount\n01/03/2024,Coffee Shop,-120\n".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void setUp() {
        repo = mock(StatementFileRepository.class);
        EncryptionService enc = new EncryptionService();
        ReflectionTestUtils.setField(enc, "base64Key", EncryptionService.generateKey());
        enc.init();
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        store = new StatementFileStore(repo, enc, new StatementFileProperties(), new StatementFileMetrics(new SimpleMeterRegistry(), repo),
                tm, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        when(repo.findIdByUserIdAndSha256(any(), anyString())).thenReturn(Optional.empty());
        when(repo.saveAndFlush(any(StatementFile.class))).thenAnswer(i -> {
            StatementFile f = i.getArgument(0);
            f.setId(UUID.randomUUID());
            return f;
        });
    }

    @Test
    void csvIsStoredWhenAllowed() {
        StatementFileStore.StoreResult r = store.storeDetailed(user, csv, "wallet.csv", true);

        assertThat(r.outcome()).isEqualTo(StatementFileStore.StoreOutcome.STORED);
        ArgumentCaptor<StatementFile> cap = ArgumentCaptor.forClass(StatementFile.class);
        verify(repo).saveAndFlush(cap.capture());
        assertThat(cap.getValue().getFileType()).isEqualTo("csv");
    }

    @Test
    void csvIsStillUnsupportedForEveryOtherCaller() {
        assertThat(store.storeDetailed(user, csv, "wallet.csv").outcome()).isEqualTo(StatementFileStore.StoreOutcome.UNSUPPORTED);
        assertThat(store.storeDetailed(user, csv, "wallet.csv", false).outcome()).isEqualTo(StatementFileStore.StoreOutcome.UNSUPPORTED);
    }
}
