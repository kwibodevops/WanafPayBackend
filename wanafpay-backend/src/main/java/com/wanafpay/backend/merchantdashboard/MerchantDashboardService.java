package com.wanafpay.backend.merchantdashboard;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.wanafpay.backend.crossborder.FxRateBoard;
import com.wanafpay.backend.merchantdashboard.MerchantMembers.Member;
import com.wanafpay.backend.settlement.MerchantSettlementService;

/** Read models for the merchant dashboard: overview numbers, exchange rates and notifications. */
@Service
public class MerchantDashboardService {

    /** Business day boundaries follow the merchant's market. */
    private static final Map<String, ZoneId> MARKET_ZONES = Map.of(
            "TZ", ZoneId.of("Africa/Dar_es_Salaam"),
            "AE", ZoneId.of("Asia/Dubai"));
    private static final int SERIES_DAYS = 14;
    private static final int PAGE = 20;

    /** Payments this member may see. Uses :merchant, :allPayments and :branch. */
    private static final String VISIBLE_PAYMENTS = """
            FROM merchant_payments p
            JOIN merchant_payment_requests r ON r.id = p.request_id AND r.merchant_id = p.merchant_id
            WHERE p.merchant_id = :merchant AND NOT r.sandbox_developer
              AND (:allPayments OR r.branch_id = CAST(:branch AS uuid))
            """;

    /** Notifications this member may see. Uses :merchant, :user, :allPayments, :branch, :finance and :owner. */
    private static final String VISIBLE_NOTIFICATIONS = """
            FROM merchant_notifications n
            LEFT JOIN merchant_notification_reads rd ON rd.notification_id = n.id AND rd.username = :user
            WHERE n.merchant_id = :merchant
              AND (n.audience = 'ALL'
                OR (n.audience = 'PAYMENTS' AND (:allPayments OR n.branch_id = CAST(:branch AS uuid)))
                OR (n.audience = 'FINANCE' AND :finance)
                OR (n.audience = 'USER' AND (:owner OR n.recipient = :user)))
            """;

    private final JdbcClient jdbc;
    private final MerchantMembers members;
    private final MerchantSettlementService settlements;
    private final FxRateBoard fx;

    public MerchantDashboardService(JdbcClient jdbc, MerchantMembers members, MerchantSettlementService settlements,
            FxRateBoard fx) {
        this.jdbc = jdbc;
        this.members = members;
        this.settlements = settlements;
        this.fx = fx;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview overview(UUID merchantId, String actor) {
        Member member = members.require(merchantId, actor);
        var workspace = member.workspace();
        ZoneId zone = MARKET_ZONES.getOrDefault(workspace.countryCode(), ZoneId.of("UTC"));
        String liveAccess = jdbc.sql("SELECT status FROM merchant_live_access WHERE merchant_id = :merchant")
                .param("merchant", merchantId).query(String.class).optional().orElse("NOT_REQUESTED");
        String environment = "APPROVED".equals(workspace.kybStatus()) && "APPROVED".equals(liveAccess)
                ? "LIVE" : "SANDBOX";

        Period thisMonth = null;
        Period lastMonth = null;
        List<Day> days = null;
        boolean readsPayments = member.readsAllPayments() || member.readsBranchPayments();
        if (readsPayments) {
            ZonedDateTime monthStart = ZonedDateTime.now(zone).withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS);
            thisMonth = period(member, monthStart.toOffsetDateTime(), monthStart.plusMonths(1).toOffsetDateTime());
            lastMonth = period(member, monthStart.minusMonths(1).toOffsetDateTime(), monthStart.toOffsetDateTime());
            days = series(member, zone);
        }

        MerchantSettlementService.Balance balance = null;
        Pending pending = null;
        if (member.readsFinance()) {
            balance = settlements.balance(merchantId, workspace.currencyCode());
            pending = jdbc.sql("""
                    SELECT count(*) AS count, COALESCE(sum(amount_minor), 0) AS amount_minor
                    FROM merchant_settlements WHERE merchant_id = :merchant AND status = 'PENDING'
                    """).param("merchant", merchantId).query(Pending.class).single();
        }

        return new Overview(workspace.legalName(), workspace.currencyCode(), zone.getId(), member.role(),
                workspace.kybStatus(), liveAccess, environment, balance, pending, thisMonth, lastMonth, days,
                unread(member));
    }

    @Transactional(readOnly = true)
    public FxRates rates(UUID merchantId, String actor) {
        members.require(merchantId, actor);
        // The rates come from the simulated FX desk until a live rate provider is connected.
        return new FxRates("SIMULATOR", OffsetDateTime.now(), fx.rates());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public NotificationPage notifications(UUID merchantId, String actor, boolean unreadOnly, int offset) {
        if (offset < 0 || offset > 100_000) {
            throw MerchantMembers.problem(HttpStatus.BAD_REQUEST, "INVALID_NOTIFICATION_PAGE", "Use a valid offset.");
        }
        Member member = members.require(merchantId, actor);
        List<Notification> items = visible(member, "SELECT n.id, n.event_type, n.subject_ref, n.currency_code, "
                + "n.amount_minor, n.created_at, rd.notification_id IS NOT NULL AS read "
                + VISIBLE_NOTIFICATIONS
                + " AND (NOT :unreadOnly OR rd.notification_id IS NULL)"
                + " ORDER BY n.created_at DESC, n.id LIMIT " + (PAGE + 1) + " OFFSET :offset")
                .param("unreadOnly", unreadOnly).param("offset", offset).query(Notification.class).list();
        boolean hasMore = items.size() > PAGE;
        return new NotificationPage(items.subList(0, Math.min(PAGE, items.size())), hasMore, unread(member));
    }

    @Transactional
    public NotificationPage markRead(UUID merchantId, UUID notificationId, String actor) {
        Member member = members.require(merchantId, actor);
        boolean exists = visible(member, "SELECT EXISTS (SELECT 1 " + VISIBLE_NOTIFICATIONS + " AND n.id = :id)")
                .param("id", notificationId).query(Boolean.class).single();
        if (!exists) {
            throw MerchantMembers.problem(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND", "The notification does not exist.");
        }
        jdbc.sql("""
                INSERT INTO merchant_notification_reads (notification_id, username) VALUES (:id, :user)
                ON CONFLICT (notification_id, username) DO NOTHING
                """).param("id", notificationId).param("user", actor).update();
        return notifications(merchantId, actor, false, 0);
    }

    @Transactional
    public NotificationPage markAllRead(UUID merchantId, String actor) {
        Member member = members.require(merchantId, actor);
        visible(member, "INSERT INTO merchant_notification_reads (notification_id, username) SELECT n.id, :user "
                + VISIBLE_NOTIFICATIONS + " AND rd.notification_id IS NULL"
                + " ON CONFLICT (notification_id, username) DO NOTHING").update();
        return notifications(merchantId, actor, false, 0);
    }

    private long unread(Member member) {
        return visible(member, "SELECT count(*) " + VISIBLE_NOTIFICATIONS + " AND rd.notification_id IS NULL")
                .query(Long.class).single();
    }

    private JdbcClient.StatementSpec visible(Member member, String sql) {
        return jdbc.sql(sql).param("merchant", member.workspace().id()).param("user", member.username())
                .param("allPayments", member.readsAllPayments())
                .param("branch", member.branchId(), java.sql.Types.OTHER)
                .param("finance", member.readsFinance()).param("owner", member.isOwner());
    }

    private Period period(Member member, OffsetDateTime from, OffsetDateTime to) {
        Totals payments = payments(member, "SELECT count(*) AS count, COALESCE(sum(p.amount_minor), 0) AS amount_minor "
                + VISIBLE_PAYMENTS + " AND p.confirmed_at >= :from AND p.confirmed_at < :to")
                .param("from", from).param("to", to).query(Totals.class).single();
        Totals refunds = payments(member, """
                SELECT count(*) AS count, COALESCE(sum(f.amount_minor), 0) AS amount_minor
                FROM merchant_refunds f
                JOIN merchant_payments p ON p.id = f.payment_id AND p.merchant_id = f.merchant_id
                JOIN merchant_payment_requests r ON r.id = p.request_id AND r.merchant_id = p.merchant_id
                WHERE f.merchant_id = :merchant AND NOT r.sandbox_developer
                  AND (:allPayments OR r.branch_id = CAST(:branch AS uuid))
                  AND f.refunded_at >= :from AND f.refunded_at < :to
                """).param("from", from).param("to", to).query(Totals.class).single();
        return new Period(from, to, payments.count(), payments.amountMinor(), refunds.count(), refunds.amountMinor());
    }

    private List<Day> series(Member member, ZoneId zone) {
        LocalDate today = LocalDate.now(zone);
        return payments(member, """
                SELECT d.day::date AS date, count(x.id) AS payment_count, COALESCE(sum(x.amount_minor), 0) AS payments_minor
                FROM generate_series(CAST(:start AS date), CAST(:end AS date), interval '1 day') AS d(day)
                LEFT JOIN (SELECT p.id, p.amount_minor, (p.confirmed_at AT TIME ZONE :zone)::date AS local_day
                """ + VISIBLE_PAYMENTS + """
                      AND p.confirmed_at >= (CAST(:start AS timestamp) AT TIME ZONE :zone)) x
                    ON x.local_day = d.day::date
                GROUP BY d.day ORDER BY d.day
                """).param("start", today.minusDays(SERIES_DAYS - 1)).param("end", today)
                .param("zone", zone.getId()).query(Day.class).list();
    }

    private JdbcClient.StatementSpec payments(Member member, String sql) {
        return jdbc.sql(sql).param("merchant", member.workspace().id())
                .param("allPayments", member.readsAllPayments())
                .param("branch", member.branchId(), java.sql.Types.OTHER);
    }

    private record Totals(long count, long amountMinor) {}

    /**
     * Money fields are null when the member's role may not see them:
     * balance and pendingSettlements need OWNER or FINANCE; the payment numbers need a payment-reading role.
     */
    public record Overview(String legalName, String currencyCode, String timeZone, String role, String kybStatus,
            String liveAccessStatus, String environment, MerchantSettlementService.Balance balance,
            Pending pendingSettlements, Period thisMonth, Period lastMonth, List<Day> daily,
            long unreadNotifications) {}

    public record Pending(long count, long amountMinor) {}

    public record Period(OffsetDateTime from, OffsetDateTime to, long paymentCount, long paymentsMinor,
            long refundCount, long refundsMinor) {}

    public record Day(LocalDate date, long paymentCount, long paymentsMinor) {}

    public record FxRates(String source, OffsetDateTime asOf, List<FxRateBoard.Rate> rates) {}

    /** subjectRef: payment, refund or settlement id; for SUPPORT_* it is "ticketId:eventId". */
    public record Notification(UUID id, String eventType, String subjectRef, String currencyCode, Long amountMinor,
            OffsetDateTime createdAt, boolean read) {}

    public record NotificationPage(List<Notification> items, boolean hasMore, long unreadCount) {}
}
