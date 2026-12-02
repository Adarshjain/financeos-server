package com.financeos.core.observability;

/**
 * Shared event vocabulary constants across FinanceOS.
 * <p>
 * Naming convention: {@code <domain>.<action>.<outcome>}, lowercase, dot-separated.
 * This class defines the authoritative machine-readable event vocabulary for log searching
 * and metric aggregation. The client tier mirrors this vocabulary (§11.3).
 */
public final class Events {

    private Events() {
        // Utility class
    }

    // System & Lifecycle Events
    public static final String APP_STARTED = "app.started";
    public static final String APP_CONFIG_SUSPECT = "app.config.suspect";
    public static final String NSE_UNREACHABLE = "nse.unreachable";
    public static final String CLIENT_WARM_PING_FAILED = "client.warm_ping.failed";
    public static final String CLIENT_WARM_PING_RECOVERED = "client.warm_ping.recovered";

    // HTTP & Security Events
    public static final String HTTP_REQUEST = "http.request";
    public static final String AUTH_DENIED = "auth.denied";
    public static final String REQUEST_FAILED = "request.failed";
    public static final String AUTH_CORS_REJECTED = "auth.cors.rejected";

    // Auth & Session Events
    public static final String AUTH_LOGIN_SUCCEEDED = "auth.login.succeeded";
    public static final String AUTH_LOGIN_FAILED = "auth.login.failed";
    public static final String AUTH_SIGNUP_SUCCEEDED = "auth.signup.succeeded";
    public static final String AUTH_SIGNUP_REJECTED = "auth.signup.rejected";
    public static final String AUTH_SIGNUP_THROTTLED = "auth.signup.throttled";
    public static final String AUTH_SESSION_CREATED = "auth.session.created";
    public static final String AUTH_SESSION_ORPHANED = "auth.session.orphaned";
    // Note: JDBC-backed session expiry is unobservable because Spring Session performs a bulk SQL DELETE without publishing per-session events.

    // App lock (passkeys) Events
    public static final String APP_LOCK_ENROLLED = "auth.app_lock.enrolled";
    public static final String APP_LOCK_DISABLED = "auth.app_lock.disabled";
    public static final String APP_LOCK_DENIED = "auth.app_lock.denied";
    public static final String APP_LOCK_UNLOCKED = "auth.app_lock.unlocked";
    public static final String APP_LOCK_UNLOCK_FAILED = "auth.app_lock.unlock_failed";
    public static final String APP_LOCK_SESSION_ENDED = "auth.app_lock.session_ended";

    // Google OAuth Events
    public static final String OAUTH_GOOGLE_AUTHORIZE_STARTED = "oauth.google.authorize.started";
    public static final String OAUTH_GOOGLE_CALLBACK_RECEIVED = "oauth.google.callback.received";
    public static final String OAUTH_GOOGLE_TOKEN_EXCHANGED = "oauth.google.token.exchanged";
    public static final String OAUTH_GOOGLE_CALLBACK_FAILED = "oauth.google.callback.failed";

    // Gmail OAuth Events
    public static final String OAUTH_GMAIL_AUTHORIZE_STARTED = "oauth.gmail.authorize.started";
    public static final String OAUTH_GMAIL_CALLBACK_RECEIVED = "oauth.gmail.callback.received";
    public static final String OAUTH_GMAIL_TOKEN_EXCHANGED = "oauth.gmail.token.exchanged";
    public static final String OAUTH_GMAIL_CALLBACK_FAILED = "oauth.gmail.callback.failed";

    // LLM Events
    public static final String LLM_ATTEMPT = "llm.attempt";
    public static final String LLM_CIRCUIT_OPENED = "llm.circuit.opened";
    public static final String LLM_CIRCUIT_CLOSED = "llm.circuit.closed";
    public static final String LLM_CHAIN_EXHAUSTED = "llm.chain.exhausted";
    public static final String LLM_BUCKET_COOLDOWN = "llm.bucket.cooldown";
    public static final String STATEMENT_AI_DETAILS_FILLED = "statement.ai_details.filled";
    public static final String STATEMENT_AI_DETAILS_SKIPPED = "statement.ai_details.skipped";

    // Job Events
    public static final String JOB_STARTED = "job.started";
    public static final String JOB_COMPLETED = "job.completed";
    public static final String JOB_FAILED = "job.failed";

    // Ingestion & Parsing Events (Phase 5B)
    public static final String INGEST_ITEM_FAILED = "ingest.item_failed";
    public static final String STATEMENT_REFRESHED = "statement.refreshed";
    public static final String STATEMENT_NUMBER_DRIFT = "statement.number_drift";
    public static final String BILL_PAYMENT_UNMERGED = "bill_payment.unmerged";
    public static final String PRICE_HELD_UNPRICED = "price.held_unpriced";
    public static final String PRICE_AMFI_EMPTY = "price.amfi_empty";
    public static final String INGEST_FILE_RECEIVED = "ingest.file.received";
    public static final String PARSE_STARTED = "parse.started";
    public static final String PARSE_COMPLETED = "parse.completed";
    public static final String PARSE_ROW_REJECTED = "parse.row.rejected";
    public static final String PARSE_FAILED = "parse.failed";
    public static final String IMPORT_PREVIEW_COMPUTED = "import.preview.computed";
    public static final String IMPORT_COMMIT_COMPLETED = "import.commit.completed";
    public static final String DEDUP_DECISION = "dedup.decision";
    public static final String INSTRUMENT_RESOLVE = "instrument.resolve";

    // Domain Decisions Events (Phase 5B)
    public static final String REWARD_RECOMPUTE_COMPLETED = "reward.recompute.completed";
    public static final String REWARD_REPORT_VIEWED = "reward.report.viewed";
    public static final String REWARD_RULE_SKIPPED = "reward.rule.skipped";
    public static final String REWARD_RECOMMEND_RANKED = "reward.recommend.ranked";
    public static final String TXN_LINK_CREATED = "txn.link.created";
    public static final String TXN_LINK_REMOVED = "txn.link.removed";
    public static final String LOAN_SCHEDULE_GENERATED = "loan.schedule.generated";
    public static final String LOAN_MATCH_ATTEMPTED = "loan.match.attempted";
    public static final String LENDING_LINKED = "lending.linked";
    public static final String LENDING_UNLINKED = "lending.unlinked";
    public static final String LENDING_MATCH_ATTEMPTED = "lending.match.attempted";
    public static final String DIVIDEND_LINKED = "dividend.linked";
    public static final String DIVIDEND_UNLINKED = "dividend.unlinked";
    /** Manual receipt override set or cleared (received_untracked / not_received / null). */
    public static final String DIVIDEND_RECEIPT_STATUS_SET = "dividend.receipt.status.set";
    public static final String DIVIDEND_MATCH_ATTEMPTED = "dividend.match.attempted";
    /** A transaction referenced by a loan/lending/dividend row was deleted; the FK is ON DELETE SET NULL. */
    public static final String OBLIGATION_REF_ORPHANED = "obligation.ref.orphaned";
    /** Merge carried loan/lending/dividend references from the absorbed transaction onto the kept one. */
    public static final String OBLIGATION_REF_REPOINTED = "obligation.ref.repointed";
    public static final String CA_CREATED = "ca.created";
    // ca.applied is intentionally omitted: corporate actions in FinanceOS are replayed dynamically
    // on read over lots rather than applied once as a discrete database state mutation.

    // Audit Trail Events (Phase 5B)
    public static final String AUDIT_MUTATION = "audit.mutation";

    // Database Events (Phase 5B/6)
    public static final String DB_SLOW_QUERY = "db.slow_query";

    // User Account Deletion Events
    public static final String ACCOUNT_DELETED = "account.deleted";
    public static final String ACCOUNT_DELETE_REJECTED = "account.delete.rejected";
    public static final String OAUTH_GOOGLE_REVOKE_FAILED = "oauth.google.revoke.failed";

    // Diagnostics & Observability Events
    public static final String DIAGNOSTICS_LOOKUP = "diagnostics.lookup";

    // Inbox Events (user snooze / dismiss / undo on a computed row)
    public static final String INBOX_ITEM_SNOOZED = "inbox.item.snoozed";
    public static final String INBOX_ITEM_DISMISSED = "inbox.item.dismissed";
    public static final String INBOX_ITEM_STATE_CLEARED = "inbox.item.state_cleared";

    // Home dashboard, built-in widgets and report datasources
    public static final String DASHBOARD_HOME_SEEDED = "dashboard.home.seeded";
    public static final String DASHBOARD_HOME_SPEND_REPORT_SKIPPED = "dashboard.home.spend_report.skipped";
    public static final String REPORT_DUPLICATED = "report.duplicated";
    public static final String REPORT_NET_WORTH_ROW_SKIPPED = "report.net_worth.row_skipped";
    public static final String REPORT_NET_WORTH_SECTION_FAILED = "report.net_worth.section_failed";
    public static final String OBLIGATIONS_SECTION_FAILED = "obligations.section.failed";
}
