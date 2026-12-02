package com.financeos.domain.categorization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.financeos.domain.categorization.builtin.BuiltinCategorizer;
import com.financeos.domain.transaction.Transaction;
import com.financeos.domain.transaction.TransactionRepository;
import com.financeos.domain.transaction.TransactionSource;
import com.financeos.domain.transaction.TransactionType;
import com.financeos.domain.user.User;
import com.financeos.support.TestCategories;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Table-imported wallet rows (columns joined by " · "): the first column is the payee, the rest is text; wallet credits. */
class CategoryAssignerWalletRowsTest {

    private static final String CARD = "₹250 paid by Example Bank Credit Card";
    private static final String ORDER = "Order 403-1234567-1234567";

    private CategoryAssigner assigner;
    private User user;

    @BeforeEach
    void setUp() {
        CategoryRuleRepository rules = mock(CategoryRuleRepository.class);
        LinkCategories links = mock(LinkCategories.class);
        when(links.targetsFor(any(Collection.class), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(Map.of());
        assigner = new CategoryAssigner(rules, links, new BuiltinCategorizer(), TestCategories.writer(rules), mock(TransactionRepository.class));
        user = new User();
        user.setId(UUID.randomUUID());
    }

    private Transaction run(String description, TransactionType type, TransactionSource source) {
        Transaction t = new Transaction();
        t.setId(UUID.randomUUID());
        t.setUser(user);
        t.setType(type);
        t.setSource(source);
        t.setAmount(new BigDecimal("100"));
        t.setSourcedDescription(description);
        assigner.assignOnArrival(List.of(t));
        return t;
    }

    private void assertDebit(String description, String category, String sub) {
        Transaction t = run(description, TransactionType.DEBIT, TransactionSource.file_upload);
        assertEquals(category, t.getCategoryKey(), description);
        if (sub != null) {
            assertEquals(sub, t.getSubcategoryKey(), description);
        }
    }

    @Test
    void anOrderPaidByCreditCardIsShoppingNotACardBill() {
        Transaction t = run("Paid on Amazon · Shampoo 100ml · ₹500 total; " + CARD + " · " + ORDER,
                TransactionType.DEBIT, TransactionSource.file_upload);
        assertEquals("shopping", t.getCategoryKey());
        assertFalse(t.isTransactionExcluded());
    }

    @Test
    void aLongItemTitleDoesNotDropThePayee() {
        assertDebit("Paid on Amazon · " + "Store item with a long title ".repeat(14) + " · " + ORDER, "shopping", null);
    }

    @Test
    void buyingAGiftCardOnAnOrderIsShoppingNotATopUp() {
        assertDebit("Paid on Amazon · Gift Code · ₹100 total; " + CARD + " · " + ORDER, "shopping", null);
    }

    @Test
    void utilityBillsPaidFromTheWalletKeepTheirCategory() {
        assertDebit("Electricity bill payment · 0000000000 · ₹500 total; " + CARD + " · " + ORDER, "bills", "bills.electricity");
        assertDebit("Mobile prepaid recharge · 0000000000 · ₹100 total; " + CARD + " · " + ORDER, "bills", "bills.mobile");
    }

    @Test
    void aPaidOnPrefixIsNotPartOfThePayee() {
        assertDebit("Paid on SWIGGY · Order P04-1234567-1234567", "food", "food.delivery");
    }

    @Test
    void aReceivedFromPrefixIsNotPartOfThePayee() {
        Transaction t = run("Received from SWIGGY · Order P04-1234567-1234567", TransactionType.CREDIT, TransactionSource.file_upload);
        assertEquals("refund", t.getCategoryKey());
    }

    @Test
    void aBankStyleRowWhoseFirstColumnIsARailStillFindsTheMerchantInTheRest() {
        assertDebit("UPI · SWIGGY ORDER", "food", "food.delivery");
    }

    @Test
    void aGatewayRowPaidByCardStaysUncategorisedNotACardBill() {
        Transaction t = run("Paid on RAZORPAY · ₹500 total; " + CARD + " · " + ORDER, TransactionType.DEBIT, TransactionSource.file_upload);
        assertNull(t.getCategoryKey());
    }

    @Test
    void addingMoneyToAWalletIsStillATopUp() {
        assertEquals("top_up", run("Add money to Amazon Pay wallet", TransactionType.DEBIT, TransactionSource.manual).getCategoryKey());
        assertEquals("top_up", run("Add money to Amazon Pay wallet", TransactionType.DEBIT, TransactionSource.file_upload).getCategoryKey());
    }

    @Test
    void aCardBillPaymentFromOtherSourcesIsStillACardBill() {
        String text = "Credit card payment of Rs 500 made · " + ORDER;
        for (TransactionSource source : List.of(TransactionSource.gmail_statement, TransactionSource.manual)) {
            assertEquals("card_bill", run(text, TransactionType.DEBIT, source).getCategoryKey(), source.name());
        }
        // a single-column upload row has no payee column to split off
        assertEquals("card_bill", run("HDFC Credit Card bill payment", TransactionType.DEBIT, TransactionSource.file_upload).getCategoryKey());
    }

    @Test
    void theJoinedTextOnlyCountsForTableImportRows() {
        Transaction t = run("Paid on Amazon · Shampoo 100ml · " + CARD, TransactionType.DEBIT, TransactionSource.gmail_statement);
        assertEquals("card_bill", t.getCategoryKey());
    }

    @Test
    void aCreditAddMoneyFromAnotherSourceIsStillASelfTransfer() {
        assertEquals("self_transfer", run("Add Money · Money added to wallet", TransactionType.CREDIT, TransactionSource.manual).getCategoryKey());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SALARY ACME CORP NOV | salary.salary",
            "Credit interest | interest",
            "UPI_MR RAVI KUMAR SHARMA |"})
    void ordinaryBankCreditsAreUnchanged(String description, String expected) {
        Transaction t = run(description, TransactionType.CREDIT, TransactionSource.file_upload);
        String actual = t.getSubcategoryKey() != null ? t.getSubcategoryKey() : t.getCategoryKey();
        assertEquals(expected, actual, description);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Added Gift Card · Gift card added | self_transfer",
            "Added Shopping Voucher · Voucher added | self_transfer",
            "Added Prime Voucher · Voucher added | self_transfer",
            "Added Money · Money added to wallet | self_transfer",
            "Add Money · Money added to wallet | self_transfer",
            "Example Bank Credit Card: Rewards earned for the last billing cycle | cashback.card_cashback",
            "Cashback - Store offer · Gift Code reference ID 0000000000000 | cashback.app_cashback",
            "Cashback - Recharge Code · Recharge code cashback | cashback.app_cashback",
            "Refund from Amazon · " + "Order 403-1234567-1234567 | refund"})
    void walletCredits(String description, String expected) {
        Transaction t = run(description, TransactionType.CREDIT, TransactionSource.file_upload);
        String actual = t.getSubcategoryKey() != null ? t.getSubcategoryKey() : t.getCategoryKey();
        assertEquals(expected, actual, description);
    }

    @Test
    void aWalletCreditIsNeverACardBill() {
        Transaction t = run("Example Bank Credit Card: Rewards earned for the last billing cycle", TransactionType.CREDIT,
                TransactionSource.file_upload);
        assertNotEquals("card_bill", t.getCategoryKey());
        assertNotEquals("refund", t.getCategoryKey());
        assertNull(t.getAppliedRule());
    }
}
