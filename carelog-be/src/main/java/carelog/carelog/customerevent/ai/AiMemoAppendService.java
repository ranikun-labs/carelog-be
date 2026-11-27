package carelog.carelog.customerevent.ai;

import carelog.carelog.auth.app.UserPrincipal;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customerevent.domain.*;
import carelog.carelog.relation.domain.*;
import carelog.carelog.user.domain.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 출시 비활성 후보. 원본/결과 결속, 보존 정책은 별도 승인 전 활성화 금지. */
@Service
@Profile("test")
@ConditionalOnProperty(name="carelog.ai-memo.enabled", havingValue="true")
public class AiMemoAppendService {
    private final UserRepository users;
    private final RelationRepository relations;
    private final CustomerEventRepository events;
    private final JdbcTemplate jdbc;
    public AiMemoAppendService(UserRepository users, RelationRepository relations, CustomerEventRepository events, JdbcTemplate jdbc) {
        this.users=users; this.relations=relations; this.events=events; this.jdbc=jdbc;
    }
    public record Request(UUID customerId, UUID intentId, Long expectedRevision, String addition) {}
    public record Receipt(boolean replayed, long revision) {}
    private record Intent(UUID org, UUID customer, UUID event, long revision, String addition) {}
    @Transactional
    public Receipt append(UserPrincipal principal, UUID eventId, Request request) {
        if (principal==null || principal.getAccountId()==null || principal.getOrganizationId()==null || principal.getPublicId()==null || !"MANAGER".equals(principal.getRole()) || eventId==null || request==null || request.customerId()==null || request.intentId()==null || request.expectedRevision()==null || request.expectedRevision()<0 || request.addition()==null || request.addition().isBlank()) throw denied();
        UUID actor=principal.getAccountId(), org=principal.getOrganizationId();
        Optional<User> ext=users.findByExternalAccountId(actor);
        Optional<User> resolved=ext.isPresent()?ext:users.externalAccountExistsIncludingDeleted(actor)?Optional.empty():users.findByAccountId(actor);
        User manager=resolved.filter(m->m.getRole()==UserRole.MANAGER && org.equals(m.getOrganizationId()) && principal.getPublicId().equals(m.getPublicId())).orElseThrow(AiMemoAppendService::denied);
        User customer=users.findByOrganizationIdAndRoleAndPublicId(org,UserRole.CUSTOMER,request.customerId()).orElseThrow(AiMemoAppendService::denied);
        Relation relation=relations.findByManagerAndCustomerForUpdate(manager,customer).orElseThrow(AiMemoAppendService::denied);
        if (relation.getStatus()!=RelationStatus.ACTIVE || !org.equals(relation.getOrganizationId())) throw denied();
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0)) IS NULL",Boolean.class,actor+":"+request.intentId());
        CustomerEvent event=events.findByOrganizationIdAndPublicIdForUpdate(org,eventId).orElseThrow(AiMemoAppendService::denied);
        if (event.getStatus()!=CustomerEventStatus.PLANNED || !event.getCustomer().getPublicId().equals(request.customerId())) throw denied();
        String addition=request.addition().trim();
        Intent desired=new Intent(org,request.customerId(),eventId,request.expectedRevision(),addition);
        List<Intent> prior=jdbc.query("SELECT organization_id, customer_id, event_id, expected_revision, addition FROM customer_event_memo_intents WHERE actor_id=? AND intent_id=?",(rs,n)->new Intent(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getLong(4),rs.getString(5)),actor,request.intentId());
        if (!prior.isEmpty()) { if (!prior.get(0).equals(desired)) throw conflict(); return new Receipt(true,event.getRevision()); }
        if (event.getRevision()!=request.expectedRevision()) throw conflict();
        String note=event.getNote(); event.updateNote(note==null?addition:note+"\n"+addition); events.flush();
        jdbc.update("INSERT INTO customer_event_memo_intents(actor_id,intent_id,organization_id,customer_id,event_id,expected_revision,addition) VALUES (?,?,?,?,?,?,?)",actor,request.intentId(),org,request.customerId(),eventId,request.expectedRevision(),addition);
        return new Receipt(false,event.getRevision());
    }
    private static CustomException denied() { return new CustomException(ExceptionStatus.ACCESS_DENIED); }
    private static CustomException conflict() { return new CustomException(ExceptionStatus.CUSTOMER_EVENT_REVISION_CONFLICT); }
}
