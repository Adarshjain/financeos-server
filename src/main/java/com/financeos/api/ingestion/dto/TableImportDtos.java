package com.financeos.api.ingestion.dto;

import com.financeos.domain.ingestion.table.TableImportMapping;
import com.financeos.domain.transaction.TransactionType;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Responses of the column-mapped import of a wallet or cash account's Excel or CSV file. */
public final class TableImportDtos {

    private TableImportDtos() {
    }

    public enum TableImportMappingSource { SAVED, GUESSED }

    public enum TableImportRowStatus { NEW, ALREADY_IN, DOUBTFUL }

    /**
     * What the file looks like. {@code headerRowIndex} is the header's row number in the file (1-based, like
     * {@code TableImportRow.rowNumber}); {@code sampleRows} are the first 20 data rows, cells by column position.
     */
    public record TableImportReadResponse(
            String fileName,
            String fileSha256,
            @Nullable UUID alreadyImportedStatementId,
            int headerRowIndex,
            List<String> headers,
            List<List<String>> sampleRows,
            int rowCount,
            String headerSignature,
            TableImportMapping mapping,
            TableImportMappingSource mappingSource,
            List<String> dateFormats) {}

    public record TableImportRow(
            int rowNumber,
            @Nullable LocalDate date,
            @Nullable String description,
            @Nullable BigDecimal amount,
            @Nullable TransactionType direction,
            @Nullable BigDecimal balance,
            TableImportRowStatus status,
            @Nullable String doubtReason,
            @Nullable UUID matchedTransactionId) {}

    public record TableImportBalanceBreak(int rowNumber, BigDecimal expected, BigDecimal found) {}

    public record TableImportPreviewResponse(
            String fileSha256,
            @Nullable UUID alreadyImportedStatementId,
            @Nullable LocalDate periodStart,
            @Nullable LocalDate periodEnd,
            List<TableImportRow> rows,
            int newCount,
            int alreadyInCount,
            int doubtfulCount,
            boolean balanceChecked,
            List<TableImportBalanceBreak> balanceBreaks) {}

    public record TableImportCommitResponse(UUID statementId, int rowsRead, int created, int matched, int skippedDoubtful) {}
}
