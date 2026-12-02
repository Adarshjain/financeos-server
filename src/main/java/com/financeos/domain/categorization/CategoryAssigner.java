package com.financeos.domain.categorization;

import com.financeos.domain.categorization.builtin.BuiltinCategorizer;
import com.financeos.domain.categorization.builtin.BuiltinMatch;
import com.financeos.domain.categorization.builtin.CategorizeInput;
import com.financeos.domain.categorization.builtin.Step;
import com.financeos.domain.transaction.CategorySource;
import com.financeos.domain.transaction.Transaction;
import com.financeos.domain.transaction.TransactionCategoryWriter;
import com.financeos.domain.transaction.TransactionRepository;
import com.financeos.domain.transaction.TransactionSource;
import com.financeos.domain.transaction.TransactionType;
import com.financeos.gmail.extract.Direction;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * "Who sets the category", in one place. The first step with an answer wins:
 * <ol>
 *   <li>the user's rules (most specific) - source RULE;</li>
 *   <li>links the transaction already has - source LINK;</li>
 *   <li>the built-in engine: keywords, known merchants, MCC - source AUTO;</li>
 *   <li>nothing: Uncategorized (a payment to a person stays here too).</li>
 * </ol>
 * {@link #assignOnArrival} runs this once when a transaction arrives and never again; editing never re-runs it.
 * {@link #recategorise} re-runs it for rows that lost the thing that set their category. A USER category is
 * never touched. Everything is batch-friendly: one rules query per user and a few link queries per call.
 */
@Component
public class CategoryAssigner {

    private final CategoryRuleRepository ruleRepository;
    private final LinkCategories linkCategories;
    private final BuiltinCategorizer engine;
    private final TransactionCategoryWriter writer;
    private final TransactionRepository transactionRepository;

    public CategoryAssigner(CategoryRuleRepository ruleRepository, LinkCategories linkCategories,
                            BuiltinCategorizer engine, TransactionCategoryWriter writer,
                            TransactionRepository transactionRepository) {
        this.ruleRepository = ruleRepository;
        this.linkCategories = linkCategories;
        this.engine = engine;
        this.writer = writer;
        this.transactionRepository = transactionRepository;
    }

    /** A suggestion for text typed in a form: from a rule or from the engine. */
    public record Suggestion(String categoryKey, String subcategoryKey, CategorySource source) {
    }

    /**
     * Arrival: gives each row that has no category yet the first answer of rules, links, engine. Rows
     * that already have a category (the caller's pick, a USER category) are left alone. Changes the entities in
     * place and does not save: callers persist them (new rows are persisted right after). Returns how many got one.
     */
    public int assignOnArrival(List<Transaction> txns) {
        return run(txns, Mode.ARRIVAL, true, null).size();
    }

    /**
     * What an alert mail adds on top of the stored row for the engine: the extracted counterparty, the sender,
     * the subject, the mail text (normalised) and the extraction template. Every field may be null.
     */
    public record ArrivalContext(String counterparty, String fromAddress, String subject, String text, String templateId) {
    }

    /** {@link #assignOnArrivalById(UUID, Collection, Map)} without mail context: the description alone. */
    @Transactional
    public int assignOnArrivalById(UUID userId, Collection<UUID> ids) {
        return assignOnArrivalById(userId, ids, Map.of());
    }

    /**
     * {@link #assignOnArrival} for rows already saved (a Gmail sync batch): loads them by id for the user and saves.
     * {@code contexts} (by transaction id) carries what the mail knew; rows without one use the description.
     */
    @Transactional
    public int assignOnArrivalById(UUID userId, Collection<UUID> ids, Map<UUID, ArrivalContext> contexts) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        List<Transaction> rows = new ArrayList<>();
        List<UUID> all = new ArrayList<>(ids);
        for (int from = 0; from < all.size(); from += 500) {
            rows.addAll(transactionRepository.findAllByIdInAndUserId(all.subList(from, Math.min(from + 500, all.size())), userId));
        }
        List<Transaction> changed = run(rows, Mode.ARRIVAL, true, null, contexts);
        if (!changed.isEmpty()) {
            transactionRepository.saveAll(changed);
        }
        return changed.size();
    }

    /**
     * Backfill: like arrival for rows already stored, but is_excluded is left exactly as it is. Changes the
     * entities in place; the caller saves the returned rows.
     */
    public List<Transaction> backfill(List<Transaction> txns) {
        return run(txns, Mode.BACKFILL, false, null);
    }

    /**
     * Re-runs rules, links and the engine for rows that are not USER's; a row nothing answers for loses its
     * category. {@code excludeRuleId} is a rule being deleted (still stored). Returns the rows that changed;
     * the caller saves them.
     */
    public List<Transaction> recategorise(List<Transaction> txns, UUID excludeRuleId) {
        return run(txns, Mode.RECATEGORISE, true, excludeRuleId);
    }

    /** What rules and then the engine say about a description typed in a form (no transaction yet). */
    @Transactional(readOnly = true)
    public Optional<Suggestion> suggest(UUID userId, String description, TransactionType type) {
        if (description == null || description.isBlank()) {
            return Optional.empty();
        }
        RuleMatcher.MatchContext ctx = RuleMatcher.MatchContext.of(description);
        if (!ctx.isBlank()) {
            Optional<CategoryRule> rule = ruleRepository.findByUserId(userId).stream()
                    .filter(r -> RuleMatcher.matches(r, ctx))
                    .filter(r -> type == null || writer.fitsType(type, r.getCategoryKey(), r.getSubcategoryKey()))
                    .max(CategorizationService.RULE_PRECEDENCE);
            if (rule.isPresent()) {
                return Optional.of(new Suggestion(rule.get().getCategoryKey(), rule.get().getSubcategoryKey(), CategorySource.RULE));
            }
        }
        BuiltinMatch m = engine.categorize(engineInput(description, description, type, null, null, null));
        return m.hasCategory()
                ? Optional.of(new Suggestion(m.categoryKey(), m.subcategoryKey(), CategorySource.AUTO))
                : Optional.empty();
    }

    /**
     * What the engine says about a stored row's text (a statement line or description): used to group
     * uncategorised rows by who was paid. Pure, no rules or links.
     */
    public BuiltinMatch analyse(String text, TransactionType type, java.math.BigDecimal amount, String mcc) {
        return engine.categorize(engineInput(text, text, type, amount, mcc, null));
    }

    // ------------------------------------------------------------------ core

    private enum Mode { ARRIVAL, BACKFILL, RECATEGORISE }

    private List<Transaction> run(List<Transaction> txns, Mode mode, boolean touchExclusion, UUID excludeRuleId) {
        return run(txns, mode, touchExclusion, excludeRuleId, Map.of());
    }

    private List<Transaction> run(List<Transaction> txns, Mode mode, boolean touchExclusion, UUID excludeRuleId,
                                  Map<UUID, ArrivalContext> contexts) {
        List<Transaction> todo = new ArrayList<>();
        if (txns != null) {
            for (Transaction t : txns) {
                if (t.getCategorySource() == CategorySource.USER) {
                    continue;
                }
                if (mode != Mode.RECATEGORISE && t.getCategoryKey() != null) {
                    continue;
                }
                todo.add(t);
            }
        }
        if (todo.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<CategoryRule>> rulesByUser = new HashMap<>();
        for (Transaction t : todo) {
            UUID userId = userId(t);
            if (userId != null && !rulesByUser.containsKey(userId)) {
                List<CategoryRule> rules = ruleRepository.findByUserId(userId);
                if (excludeRuleId != null) {
                    rules = rules.stream().filter(r -> !excludeRuleId.equals(r.getId())).toList();
                }
                rulesByUser.put(userId, rules);
            }
        }
        Map<UUID, LinkCategories.Target> links = linkCategories.targetsFor(todo, true);

        List<Transaction> changed = new ArrayList<>();
        for (Transaction t : todo) {
            String cat = null;
            String sub = null;
            CategorySource source = null;
            CategoryRule rule = bestRule(rulesByUser.getOrDefault(userId(t), List.of()), t);
            if (rule != null) {
                cat = rule.getCategoryKey();
                sub = rule.getSubcategoryKey();
                source = CategorySource.RULE;
            } else {
                LinkCategories.Target link = t.getId() == null ? null : links.get(t.getId());
                if (link != null) {
                    cat = link.categoryKey();
                    sub = link.subcategoryKey();
                    source = CategorySource.LINK;
                } else {
                    ArrivalContext mail = t.getId() == null || contexts == null ? null : contexts.get(t.getId());
                    BuiltinMatch m = categorize(t, mail);
                    if (m.hasCategory() && writer.fits(t, m.categoryKey(), m.subcategoryKey())) {
                        cat = m.categoryKey();
                        sub = m.subcategoryKey();
                        source = CategorySource.AUTO;
                    }
                }
            }
            if (source == null) {
                if (mode == Mode.RECATEGORISE && t.getCategoryKey() != null
                        && writer.set(t, null, null, CategorySource.AUTO, (CategoryRule) null, touchExclusion)) {
                    changed.add(t);
                }
                continue;
            }
            if (sameAs(t, cat, sub, source, rule)) {
                continue;
            }
            if (writer.set(t, cat, sub, source, rule, touchExclusion)) {
                changed.add(t);
            }
        }
        return changed;
    }

    private static boolean sameAs(Transaction t, String cat, String sub, CategorySource source, CategoryRule rule) {
        return Objects.equals(t.getCategoryKey(), cat) && Objects.equals(t.getSubcategoryKey(), sub)
                && t.getCategorySource() == source
                && (source != CategorySource.RULE || (t.getAppliedRule() != null && rule != null
                && Objects.equals(t.getAppliedRule().getId(), rule.getId())));
    }

    private CategoryRule bestRule(List<CategoryRule> rules, Transaction t) {
        if (rules.isEmpty()) {
            return null;
        }
        RuleMatcher.MatchContext ctx = RuleMatcher.MatchContext.of(text(t));
        if (ctx.isBlank()) {
            return null;
        }
        return rules.stream()
                .filter(r -> RuleMatcher.matches(r, ctx))
                .filter(r -> writer.fits(t, r.getCategoryKey(), r.getSubcategoryKey()))
                .max(CategorizationService.RULE_PRECEDENCE)
                .orElse(null);
    }

    private static UUID userId(Transaction t) {
        return t.getUser() == null ? null : t.getUser().getId();
    }

    /** The statement or alert text of the row (what rules match on), else the user's own description. */
    private static String text(Transaction t) {
        return t.getSourcedDescription() != null && !t.getSourcedDescription().isBlank()
                ? t.getSourcedDescription() : t.getDescription();
    }

    /** A wallet's own words before the payee ("Paid on Amazon"): not part of the name. */
    private static final java.util.regex.Pattern WALLET_PREFIX = java.util.regex.Pattern.compile(
            "^(?:paid (?:on|to|at)|received from)\\s+", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** What joins the mapped description columns of a table-imported row into one description: the first column reads as the payee. */
    public static final String COLUMN_JOINER = " · ";

    /**
     * The payee of a row: its whole description, except a table-imported row (a file upload with columns joined by
     * {@link #COLUMN_JOINER}, no mail around it), whose first column is the payee and the rest text.
     */
    private static String payeeOf(Transaction t, ArrivalContext mail) {
        return mail != null ? text(t) : payeeText(text(t), t.getSource());
    }

    /** {@link #payeeOf(Transaction, ArrivalContext)} for a stored description and its source, with no mail. */
    public static String payeeText(String text, TransactionSource source) {
        if (text == null || source != TransactionSource.file_upload) {
            return text;
        }
        int at = text.indexOf(COLUMN_JOINER);
        if (at <= 0) {
            return text;
        }
        String first = WALLET_PREFIX.matcher(text.substring(0, at).trim()).replaceFirst("").trim();
        return first.isEmpty() ? text : first;
    }

    /**
     * The engine's answer for a row. A table row's first-column payee decides; when that gives no category the whole
     * description is tried as before, but only a non-LINK answer is taken (a split card payment is not a card bill).
     */
    private BuiltinMatch categorize(Transaction t, ArrivalContext mail) {
        String text = text(t);
        String payee = payeeOf(t, mail);
        BuiltinMatch m = engine.categorize(engineInput(text, payee, t.getType(), t.getAmount(), t.getMcc(), mail));
        if (m.hasCategory() || payee == null || payee.equals(text)) {
            return m;
        }
        BuiltinMatch whole = engine.categorize(engineInput(text, text, t.getType(), t.getAmount(), t.getMcc(), mail));
        return whole.hasCategory() && whole.step() != Step.LINK ? whole : m;
    }

    /** The description plays both counterparty and text: a statement line has no separate mail around it. */
    private static CategorizeInput engineInput(String description, String payee, TransactionType type, java.math.BigDecimal amount, String mcc,
                                               ArrivalContext mail) {
        Direction direction = type == null ? null : type == TransactionType.CREDIT ? Direction.CREDIT : Direction.DEBIT;
        if (mail == null) {
            return new CategorizeInput(payee, direction, amount, null, null, description, null, mcc);
        }
        // the mail's own fields, as the offline eval fed them; the description fills what the mail did not give
        String counterparty = mail.counterparty() == null || mail.counterparty().isBlank() ? description : mail.counterparty();
        String text = mail.text() == null || mail.text().isBlank() ? description : mail.text();
        return new CategorizeInput(counterparty, direction, amount, mail.fromAddress(), mail.subject(), text,
                mail.templateId(), mcc);
    }
}
