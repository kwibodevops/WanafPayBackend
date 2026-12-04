package com.wanafpay.backend.support;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.wanafpay.backend.merchantdashboard.MerchantMembers;
import com.wanafpay.backend.merchantdashboard.MerchantMembers.Member;
import com.wanafpay.backend.support.SupportService.Status;
import com.wanafpay.backend.support.SupportService.Topic;

/**
 * Support tickets opened by merchant team members. Tickets are rows in support_cases with
 * origin MERCHANT, so WanafPay staff answer them from the existing support queue.
 */
@Service
public class MerchantSupportService {

    private static final Set<Topic> MERCHANT_TOPICS = Set.of(Topic.PAYMENT, Topic.PAYOUT, Topic.REFUND, Topic.OTHER);
    private static final int PAGE = 20;
    private static final int MAX_OPEN_TICKETS = 20;
    private static final String TICKET_FIELDS = """
            id, topic, summary, transaction_reference, status, opened_by, opened_at, updated_at, resolved_at,
            assigned_to IS NOT NULL AS assigned
            """;

    private final JdbcClient jdbc;
    private final MerchantMembers members;

    public MerchantSupportService(JdbcClient jdbc, MerchantMembers members) {
        this.jdbc = jdbc;
        this.members = members;
    }

    @Transactional(readOnly = true)
    public TicketPage list(UUID merchantId, String actor, Status status, int offset) {
        if (offset < 0 || offset > 100_000) {
            throw SupportService.problem(HttpStatus.BAD_REQUEST, "INVALID_SUPPORT_PAGE", "Use a valid offset.");
        }
        Member member = members.require(merchantId, actor);
        List<Ticket> items = jdbc.sql("SELECT " + TICKET_FIELDS + """
                FROM support_cases
                WHERE merchant_id = :merchant AND (:seesAll OR opened_by = :actor)
                  AND (CAST(:status AS text) IS NULL OR status = :status)
                ORDER BY updated_at DESC, id
                """ + " LIMIT " + (PAGE + 1) + " OFFSET :offset")
                .param("merchant", merchantId).param("seesAll", seesAll(member)).param("actor", actor)
                .param("status", status == null ? null : status.name(), java.sql.Types.VARCHAR)
                .param("offset", offset).query(Ticket.class).list();
        return new TicketPage(items.subList(0, Math.min(PAGE, items.size())), items.size() > PAGE);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketDetail open(UUID merchantId, String actor, OpenTicket request) {
        Member member = members.require(merchantId, actor);
        String summary = clean(request.summary());
        String message = clean(request.message());
        String reference = request.transactionReference() == null || request.transactionReference().isBlank()
                ? null : request.transactionReference().strip();
        if (request.topic() == null || !MERCHANT_TOPICS.contains(request.topic()) || summary == null
                || summary.length() > 180 || message == null || message.length() > 2000
                || (reference != null && !reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,149}"))) {
            throw SupportService.problem(HttpStatus.BAD_REQUEST, "INVALID_SUPPORT_TICKET",
                    "Choose a topic and write a short summary and a message.");
        }
        // Lock the merchant row so two parallel requests cannot pass the open-ticket limit together.
        jdbc.sql("SELECT id FROM merchants WHERE id = :merchant FOR UPDATE")
                .param("merchant", merchantId).query(UUID.class).single();
        long open = jdbc.sql("""
                SELECT count(*) FROM support_cases WHERE merchant_id = :merchant AND status <> 'RESOLVED'
                """).param("merchant", merchantId).query(Long.class).single();
        if (open >= MAX_OPEN_TICKETS) {
            throw SupportService.problem(HttpStatus.CONFLICT, "SUPPORT_TICKET_LIMIT",
                    "Your business already has " + MAX_OPEN_TICKETS + " open tickets. Wait for one to be resolved.");
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO support_cases (id, origin, topic, summary, transaction_reference, opened_by, merchant_id)
                VALUES (:id, 'MERCHANT', :topic, :summary, :reference, :actor, :merchant)
                """).param("id", id).param("topic", request.topic().name()).param("summary", summary)
                .param("reference", reference, java.sql.Types.VARCHAR).param("actor", actor)
                .param("merchant", merchantId).update();
        addMessage(id, actor, "NOTE", message);
        return detail(member, id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TicketDetail detail(UUID merchantId, UUID ticketId, String actor) {
        return detail(members.require(merchantId, actor), ticketId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketDetail reply(UUID merchantId, UUID ticketId, String actor, Reply request) {
        Member member = members.require(merchantId, actor);
        String message = clean(request.message());
        if (message == null || message.length() > 2000) {
            throw SupportService.problem(HttpStatus.BAD_REQUEST, "INVALID_SUPPORT_MESSAGE", "Write a message up to 2000 characters.");
        }
        Ticket ticket = find(member, ticketId, true);
        if (ticket.status() == Status.RESOLVED) {
            // A reply on a resolved ticket reopens it for the agent who resolved it.
            jdbc.sql("""
                    UPDATE support_cases SET status = 'IN_PROGRESS', resolved_at = NULL, updated_at = clock_timestamp()
                    WHERE id = :id
                    """).param("id", ticketId).update();
            addMessage(ticketId, actor, "REOPENED", message);
        } else {
            jdbc.sql("UPDATE support_cases SET updated_at = clock_timestamp() WHERE id = :id")
                    .param("id", ticketId).update();
            addMessage(ticketId, actor, "NOTE", message);
        }
        return detail(member, ticketId);
    }

    private TicketDetail detail(Member member, UUID ticketId) {
        Ticket ticket = find(member, ticketId, false);
        List<Message> messages = jdbc.sql("""
                SELECT e.id, e.action, e.occurred_at,
                       CASE WHEN s.username IS NOT NULL THEN 'MERCHANT' ELSE 'WANAFPAY' END AS sender,
                       CASE WHEN s.username IS NOT NULL THEN e.actor END AS author,
                       CASE WHEN e.merchant_visible THEN e.note END AS note
                FROM support_case_events e
                LEFT JOIN merchant_staff s ON s.merchant_id = :merchant AND s.username = e.actor
                WHERE e.case_id = :id
                  AND (e.merchant_visible OR e.action IN ('OPENED', 'ASSIGNED', 'RESOLVED', 'REOPENED'))
                ORDER BY e.id
                """).param("merchant", member.workspace().id()).param("id", ticketId).query(Message.class).list();
        return new TicketDetail(ticket, messages);
    }

    private Ticket find(Member member, UUID ticketId, boolean lock) {
        return jdbc.sql("SELECT " + TICKET_FIELDS + """
                FROM support_cases WHERE id = :id AND merchant_id = :merchant AND (:seesAll OR opened_by = :actor)
                """ + (lock ? " FOR UPDATE" : "")).param("id", ticketId).param("merchant", member.workspace().id())
                .param("seesAll", seesAll(member)).param("actor", member.username())
                .query(Ticket.class).optional().orElseThrow(() -> SupportService.problem(HttpStatus.NOT_FOUND,
                        "SUPPORT_TICKET_NOT_FOUND", "The support ticket does not exist."));
    }

    private void addMessage(UUID ticketId, String actor, String action, String note) {
        jdbc.sql("""
                INSERT INTO support_case_events (case_id, actor, action, note, merchant_visible)
                VALUES (:id, :actor, :action, :note, true)
                """).param("id", ticketId).param("actor", actor).param("action", action).param("note", note).update();
    }

    /** OWNER, FINANCE and SUPPORT see every ticket of the business; other roles see their own. */
    private static boolean seesAll(Member member) {
        return member.readsAllPayments();
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    public record OpenTicket(Topic topic, String summary, String transactionReference, String message) {}
    public record Reply(String message) {}
    public record Ticket(UUID id, Topic topic, String summary, String transactionReference, Status status,
            String openedBy, OffsetDateTime openedAt, OffsetDateTime updatedAt, OffsetDateTime resolvedAt,
            boolean assigned) {}
    /** sender: MERCHANT or WANAFPAY. author: the team member's email for MERCHANT messages, else null. */
    public record Message(long id, String action, OffsetDateTime occurredAt, String sender, String author, String note) {}
    public record TicketDetail(Ticket ticket, List<Message> messages) {}
    public record TicketPage(List<Ticket> items, boolean hasMore) {}
}
