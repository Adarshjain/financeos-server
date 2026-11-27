package com.financeos.domain.ingestion.table;

import com.financeos.core.exception.ValidationException;

import java.util.List;

/**
 * Which column of a wallet or cash export holds what. Column numbers are 0-based positions in the header row.
 * {@code descriptionColumns} are joined with " · " (blanks skipped). Which of the amount columns apply depends on
 * {@code amountMode}: SIGNED and AMOUNT_AND_TYPE use {@code amountColumn} (AMOUNT_AND_TYPE also {@code typeColumn}),
 * DEBIT_CREDIT uses {@code debitColumn} and {@code creditColumn}.
 */
public record TableImportMapping(
        Integer dateColumn,
        String dateFormat,
        List<Integer> descriptionColumns,
        AmountMode amountMode,
        Integer amountColumn,
        Integer debitColumn,
        Integer creditColumn,
        Integer typeColumn,
        Integer balanceColumn,
        Integer statusColumn) {

    public enum AmountMode { SIGNED, DEBIT_CREDIT, AMOUNT_AND_TYPE }

    /** The date formats a mapping may name; each also accepts a trailing time. Excel date cells need none of them. */
    public static final List<String> DATE_FORMATS = List.of(
            "dd/MM/yyyy", "dd-MM-yyyy", "dd.MM.yyyy", "MM/dd/yyyy", "yyyy-MM-dd",
            "dd MMM yyyy", "dd-MMM-yyyy", "dd MMM yy", "d MMM yyyy");

    public TableImportMapping {
        descriptionColumns = descriptionColumns == null ? List.of() : List.copyOf(descriptionColumns);
    }

    /** A 400 naming the problem unless every column this mapping needs is present and inside the header. */
    public void validate(int headerSize) {
        if (dateColumn == null) {
            throw new ValidationException("Pick the date column.");
        }
        if (dateFormat == null || !DATE_FORMATS.contains(dateFormat)) {
            throw new ValidationException("Pick one of the supported date formats.");
        }
        if (amountMode == null) {
            throw new ValidationException("Pick how amounts are laid out.");
        }
        switch (amountMode) {
            case SIGNED -> require(amountColumn, "amount");
            case AMOUNT_AND_TYPE -> {
                require(amountColumn, "amount");
                require(typeColumn, "type");
            }
            case DEBIT_CREDIT -> {
                require(debitColumn, "debit");
                require(creditColumn, "credit");
            }
        }
        List<Integer> all = new java.util.ArrayList<>(descriptionColumns);
        for (Integer c : new Integer[] {dateColumn, amountColumn, debitColumn, creditColumn, typeColumn, balanceColumn, statusColumn}) {
            if (c != null) {
                all.add(c);
            }
        }
        for (Integer c : all) {
            if (c == null || c < 0 || c >= headerSize) {
                throw new ValidationException("A mapped column is not in the file.");
            }
        }
    }

    private static void require(Integer column, String what) {
        if (column == null) {
            throw new ValidationException("Pick the " + what + " column.");
        }
    }
}
