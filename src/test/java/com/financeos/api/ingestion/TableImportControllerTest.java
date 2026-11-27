package com.financeos.api.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.financeos.core.exception.ValidationException;
import com.financeos.domain.ingestion.table.TableImportMapping;
import com.financeos.domain.ingestion.table.TableImportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class TableImportControllerTest {

    private static final String MAPPING = """
            {"dateColumn":0,"dateFormat":"dd/MM/yyyy","descriptionColumns":[1],"amountMode":"SIGNED","amountColumn":2}""";

    private TableImportService service;
    private TableImportController controller;
    private final UUID accountId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = mock(TableImportService.class);
        controller = new TableImportController(service, new ObjectMapper());
    }

    private static MockMultipartFile file(byte[] bytes) {
        return new MockMultipartFile("file", "wallet.csv", "text/csv", bytes);
    }

    @Test
    void previewAndCommitParseTheMappingPartAndPassTheFileOn() {
        controller.preview(accountId, file(new byte[] {1, 2}), "pw", MAPPING);
        controller.commit(accountId, file(new byte[] {1, 2}), null, MAPPING);

        ArgumentCaptor<TableImportMapping> captor = ArgumentCaptor.forClass(TableImportMapping.class);
        verify(service).preview(eq(accountId), eq("wallet.csv"), eq(new byte[] {1, 2}), eq("pw"), captor.capture());
        assertThat(captor.getValue().dateFormat()).isEqualTo("dd/MM/yyyy");
        assertThat(captor.getValue().amountMode()).isEqualTo(TableImportMapping.AmountMode.SIGNED);
        assertThat(captor.getValue().descriptionColumns()).containsExactly(1);
        verify(service).commit(eq(accountId), eq("wallet.csv"), eq(new byte[] {1, 2}), eq((String) null), any());
    }

    @Test
    void readPassesThePasswordAndNeedsNoMapping() {
        controller.read(accountId, file(new byte[] {1}), "pw");

        verify(service).read(accountId, "wallet.csv", new byte[] {1}, "pw");
    }

    @Test
    void anUnreadableMappingIsA400BeforeTheServiceIsCalled() {
        assertThatThrownBy(() -> controller.preview(accountId, file(new byte[] {1}), null, "{not json"))
                .isInstanceOf(ValidationException.class);
        verifyNoInteractions(service);
    }

    @Test
    void aFileOverFiveMegabytesIsA400BeforeTheServiceIsCalled() {
        MockMultipartFile big = file(new byte[(int) TableImportService.MAX_BYTES + 1]);

        assertThatThrownBy(() -> controller.read(accountId, big, null)).isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> controller.commit(accountId, big, null, MAPPING)).isInstanceOf(ValidationException.class);
        verifyNoInteractions(service);
    }
}
