package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.ingestion.SimulationSourceHashes;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(prefix="dts.simulation-playlist",name="enabled",havingValue="true")
public class SimulationPlaylistService {
    private static final String PROPOSAL = """
            SELECT r.id,p.license_class,k.id AS release_id,k.source_hash,k.bank_version,k.scoring_version,
                   r.status,r.item_count,(r.expires_at>clock_timestamp() AND p.projection_status='READY'
                   AND p.revision=ps.revision AND p.source_watermark=ps.source_watermark
                   AND assessment.status='ACTIVE' AND recommendation_policy.status='ACTIVE'
                   AND k.status='PUBLISHED') AS startable,k.status='PUBLISHED' AS published
            FROM learning_intelligence.recommendation r
            JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
            JOIN learning_intelligence.learner_profile p ON p.id=ps.profile_id
            JOIN learning_intelligence.knowledge_release k ON k.id=p.release_id
            JOIN learning_intelligence.learning_policy assessment ON assessment.id=p.assessment_policy_id
            JOIN learning_intelligence.learning_policy recommendation_policy ON recommendation_policy.id=r.policy_id
            WHERE p.user_id=? AND r.id=? AND k.domain='SIMULATION'
              AND p.scope_type='LICENSE' AND p.license_class=r.license_class
            """;
    private static final String EXECUTION = """
            SELECT x.id,x.recommendation_id,x.status,x.learning_timezone,x.idempotency_key,x.request_hash
            FROM learning_intelligence.learning_execution x
            JOIN learning_intelligence.recommendation r ON r.id=x.recommendation_id
            JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
            JOIN learning_intelligence.learner_profile p ON p.id=ps.profile_id
            JOIN learning_intelligence.knowledge_release k ON k.id=p.release_id
            WHERE p.user_id=? AND k.domain='SIMULATION'
            """;
    private static final Set<String> STARTABLE_ITEMS=Set.of("PLANNED","START_PENDING","IN_PROGRESS");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SimulationPracticeSource source;

    public SimulationPlaylistService(JdbcTemplate jdbc,PlatformTransactionManager manager,SimulationPracticeSource source) {
        this.jdbc=jdbc;
        this.source=source;
        this.tx=new TransactionTemplate(manager);
    }

    public record Item(UUID itemId,int position,UUID scenarioId,UUID attemptId,String status) {}
    public record View(UUID executionId,UUID proposalId,String status,String timezone,List<Item> items) {}
    public record ItemStart(Item item,String sourceStatus) {}

    boolean ownsProposal(UUID learner,UUID proposal) {
        return proposal(learner,proposal,false)!=null;
    }

    public View find(UUID learner,UUID id) {
        var execution=byId(learner,id,false);
        return execution==null ? null : view(execution);
    }

    public View start(UUID learner,UUID id,String key,String license,String timezone,String authorization) {
        requireNoTransaction();
        validateKey(key);
        String zone=timezone==null || timezone.isBlank() ? "Asia/Ho_Chi_Minh" : timezone;
        if (zone.length()>64 || !ZoneId.getAvailableZoneIds().contains(zone) || license==null || !license.matches("[A-Z0-9]{1,8}")) {
            throw new IllegalArgumentException("INVALID_SIMULATION_START_REQUEST");
        }
        String hash=digest(learner+"\n"+id+"\n"+license+"\n"+zone);
        var initial=proposal(learner,id,false);
        if (initial==null) throw conflict("SIMULATION_PLAYLIST_NOT_FOUND");
        if (!license.equals(initial.license())) throw conflict("SIMULATION_SCOPE_CHANGED");
        var existing=byProposal(learner,id);
        if (existing!=null) return replay(existing,key,hash);
        var scenarios=planned(initial);
        source.verify(learner,license,authorization,initial.bank(),initial.scoring(),manifest(initial),scenarios);
        return tx.execute(status -> {
            var locked=proposal(learner,id,true);
            var raced=byProposal(learner,id);
            if (raced!=null) return replay(raced,key,hash);
            if (locked==null || !locked.equals(initial) || !locked.startable() || !"READY".equals(locked.status())) {
                throw conflict("SIMULATION_PROPOSAL_NOT_STARTABLE");
            }
            String reviewLock=lockReview(id);
            UUID execution=UUID.randomUUID();
            one(jdbc.update("""
                    INSERT INTO learning_intelligence.learning_execution
                        (id,recommendation_id,source_service,learning_timezone,idempotency_key,request_hash,source_start_payload,status,started_at)
                    VALUES (?,?,'dts-practice',?,?,?,?::jsonb,'IN_PROGRESS',clock_timestamp())
                    """,execution,id,zone,key,hash,reviewLock));
            int count=jdbc.update("""
                    INSERT INTO learning_intelligence.execution_item(id,execution_id,recommendation_item_id,status)
                    SELECT gen_random_uuid(),?,id,'PLANNED' FROM learning_intelligence.recommendation_item
                    WHERE recommendation_id=? ORDER BY position
                    """,execution,id);
            if (count!=initial.count()) throw conflict("SIMULATION_PROPOSAL_NOT_STARTABLE");
            one(jdbc.update("""
                    UPDATE learning_intelligence.recommendation
                    SET status='CONSUMED',consumed_at=clock_timestamp()
                    WHERE id=? AND status='READY' AND expires_at>=clock_timestamp()
                    """,id));
            return view(byId(learner,execution,false));
        });
    }

    public ItemStart startItem(UUID learner,UUID executionId,UUID itemId,String key,String authorization) {
        requireNoTransaction();
        validateKey(key);
        var execution=byId(learner,executionId,false);
        if (execution==null) throw conflict("SIMULATION_PLAYLIST_NOT_FOUND");
        var item=orderedItem(execution,itemId);
        var scope=proposal(learner,execution.proposal(),false);
        if (scope==null) throw conflict("SIMULATION_PLAYLIST_NOT_FOUND");
        if (!scope.published()) throw conflict("SIMULATION_SCOPE_UNVERIFIED");
        source.verify(learner,scope.license(),authorization,scope.bank(),scope.scoring(),manifest(scope),Set.of(item.scenarioId()));
        var reserved=tx.execute(status -> {
            var locked=byId(learner,executionId,true);
            if (locked==null) throw conflict("SIMULATION_PLAYLIST_NOT_FOUND");
            var current=orderedItem(locked,itemId);
            var lockedScope=proposal(learner,locked.proposal(),true);
            if (lockedScope==null || !lockedScope.published()) throw conflict("SIMULATION_SCOPE_UNVERIFIED");
            if ("PLANNED".equals(current.status())) {
                one(jdbc.update("""
                        UPDATE learning_intelligence.execution_item SET status='START_PENDING',attempts=attempts+1
                        WHERE id=? AND status='PLANNED'
                        """,itemId));
            }
            return current;
        });

        // Practice treats create eventId as an idempotent, owner-scoped command.
        // Reuse the persisted item UUID even if the reply was lost before recording the attempt.
        var result=source.startOrResume(itemId,reserved.attemptId(),reserved.scenarioId(),
                scope.license(),scope.bank(),scope.scoring(),authorization);
        return tx.execute(status -> recordAttempt(learner,executionId,itemId,result));
    }

    record ReconcileTarget(Item item,String license,String bank,String scoring,String manifest,
                           String catalogHash,boolean playlistCompleted) {}

    ReconcileTarget reconcileTarget(UUID learner,UUID executionId,UUID itemId) {
        var execution=byId(learner,executionId,false);
        if (execution==null) throw conflict("SIMULATION_PLAYLIST_NOT_FOUND");
        var rows=items(execution);
        var item=rows.stream().filter(row -> itemId.equals(row.itemId())).findFirst()
                .orElseThrow(() -> conflict("SIMULATION_PLAYLIST_NOT_FOUND"));
        if ("APPLIED".equals(item.status())) {
            return new ReconcileTarget(item,null,null,null,null,null,"COMPLETED".equals(execution.status()));
        }
        if (item.attemptId()==null || !"IN_PROGRESS".equals(execution.status())
                || !Set.of("IN_PROGRESS","COMPLETED_SYNC_PENDING").contains(item.status())
                || rows.stream().anyMatch(prior -> prior.position()<item.position() && !"APPLIED".equals(prior.status()))) {
            throw conflict("SIMULATION_ITEM_NOT_STARTABLE");
        }
        var scope=proposal(learner,execution.proposal(),false);
        if (scope==null || !scope.published()) throw conflict("SIMULATION_SCOPE_UNVERIFIED");
        var catalogHash=jdbc.queryForObject("""
                SELECT m.source_content_hash FROM learning_intelligence.execution_item i
                JOIN learning_intelligence.recommendation_item ri ON ri.id=i.recommendation_item_id
                JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id
                WHERE i.id=? AND i.execution_id=? AND m.release_id=?
                """,String.class,itemId,executionId,scope.release());
        return new ReconcileTarget(item,scope.license(),scope.bank(),scope.scoring(),manifest(scope),catalogHash,false);
    }

    ItemStart recordResultState(UUID learner,UUID execution,UUID item,SimulationPracticeSource.Attempt result) {
        if (result.status()!=SimulationPracticeSource.SourceStatus.COMPLETED
                && result.status()!=SimulationPracticeSource.SourceStatus.CANCELLED) {
            var target=reconcileTarget(learner,execution,item);
            return new ItemStart(target.item(),result.status().name());
        }
        return tx.execute(status -> recordAttempt(learner,execution,item,result));
    }

    private ItemStart recordAttempt(UUID learner,UUID executionId,UUID itemId,SimulationPracticeSource.Attempt result) {
        var execution=byId(learner,executionId,true);
        if (execution==null) throw conflict("SIMULATION_PLAYLIST_NOT_FOUND");
        var found=items(execution).stream().filter(i -> i.itemId().equals(itemId)).findFirst()
                .orElseThrow(() -> conflict("SIMULATION_PLAYLIST_NOT_FOUND"));
        if (found.attemptId()!=null && !found.attemptId().equals(result.id())) throw conflict("SIMULATION_ATTEMPT_MISMATCH");
        if (!Set.of("APPLIED","ABANDONED","COMPLETED_SYNC_PENDING").contains(found.status())) {
            String next=switch (result.status()) {
                case CANCELLED -> "ABANDONED";
                case COMPLETED -> "COMPLETED_SYNC_PENDING";
                default -> "IN_PROGRESS";
            };
            one(jdbc.update("""
                    UPDATE learning_intelligence.execution_item SET source_attempt_id=?,status=?,
                        started_at=coalesce(started_at,clock_timestamp())
                    WHERE id=? AND status IN ('START_PENDING','IN_PROGRESS')
                    """,result.id(),next,itemId));
            if ("ABANDONED".equals(next)) {
                one(jdbc.update("""
                        UPDATE learning_intelligence.learning_execution
                        SET status='ABANDONED',updated_at=clock_timestamp()
                        WHERE id=? AND status='IN_PROGRESS'
                        """,executionId));
            }
            found=new Item(found.itemId(),found.position(),found.scenarioId(),result.id(),next);
        }
        return new ItemStart(found,result.status().name());
    }

    private Item orderedItem(Execution execution,UUID id) {
        var rows=items(execution);
        var item=rows.stream().filter(row -> id.equals(row.itemId())).findFirst()
                .orElseThrow(() -> conflict("SIMULATION_PLAYLIST_NOT_FOUND"));
        if (!"IN_PROGRESS".equals(execution.status()) || !STARTABLE_ITEMS.contains(item.status())
                || rows.stream().anyMatch(prior -> prior.position()<item.position() && !"APPLIED".equals(prior.status()))) {
            throw conflict("SIMULATION_ITEM_NOT_STARTABLE");
        }
        return item;
    }

    private String lockReview(UUID proposal) {
        Boolean review=jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM learning_intelligence.recommendation r
                    JOIN learning_intelligence.recommendation_item ri ON ri.recommendation_id=r.id
                    WHERE r.id=? AND (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE')))
                """,Boolean.class,proposal);
        if (!Boolean.TRUE.equals(review)) return null;
        String snapshot=jdbc.queryForObject("""
                WITH targets AS (
                    SELECT DISTINCT m.primary_skill_id,p.id AS profile_id
                    FROM learning_intelligence.recommendation r
                    JOIN learning_intelligence.recommendation_item ri ON ri.recommendation_id=r.id
                    JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id
                    JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
                    JOIN learning_intelligence.learner_profile p ON p.id=ps.profile_id
                    WHERE r.id=? AND (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE'))
                )
                SELECT CASE WHEN count(s.id)=count(*) AND count(*)>0 THEN
                   jsonb_build_object('reviewSchedules',jsonb_object_agg(t.primary_skill_id::text,
                        jsonb_build_object('id',s.id,'revision',s.revision,'policy',s.policy_id)))::text END
                FROM targets t LEFT JOIN learning_intelligence.review_schedule s
                    ON s.profile_id=t.profile_id AND s.skill_id=t.primary_skill_id AND s.status='ACTIVE'
                    AND EXISTS (SELECT 1 FROM learning_intelligence.learning_policy p
                                WHERE p.id=s.policy_id AND p.domain='SIMULATION' AND p.status='ACTIVE')
                """,String.class,proposal);
        if (snapshot==null) throw conflict("SIMULATION_REVIEW_SCHEDULE_UNAVAILABLE");
        return snapshot;
    }

    private Set<UUID> planned(Proposal proposal) {
        if (!proposal.startable() || !"READY".equals(proposal.status())) throw conflict("SIMULATION_PROPOSAL_NOT_STARTABLE");
        var ids=jdbc.query("""
                SELECT m.source_content_id FROM learning_intelligence.recommendation_item i
                JOIN learning_intelligence.content_mapping m ON m.id=i.mapping_id
                WHERE i.recommendation_id=? AND m.release_id=?
                """,(r,n) -> r.getObject(1,UUID.class),proposal.id(),proposal.release());
        Set<UUID> unique=ids.stream().collect(Collectors.toUnmodifiableSet());
        if (unique.size()!=proposal.count()) throw conflict("SIMULATION_PROPOSAL_NOT_STARTABLE");
        return unique;
    }

    private static String manifest(Proposal scope) {
        return SimulationSourceHashes.manifestFor(scope.release(),scope.sourceHash(),scope.bank(),scope.scoring())
                .orElseThrow(() -> conflict("SIMULATION_SCOPE_UNVERIFIED"));
    }

    private View replay(Execution execution,String key,String hash) {
        if (!execution.key().equals(key) || !execution.hash().equals(hash)) throw conflict("SIMULATION_START_CONFLICT");
        return view(execution);
    }

    private Proposal proposal(UUID learner,UUID id,boolean lock) {
        return jdbc.query(PROPOSAL+(lock ? " FOR UPDATE OF r FOR SHARE OF k,p" : ""), (r,n) -> new Proposal(
                r.getObject(1,UUID.class),r.getString(2),r.getObject(3,UUID.class),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getInt(8),r.getBoolean(9),r.getBoolean(10)),learner,id)
                .stream().findFirst().orElse(null);
    }

    private Execution byProposal(UUID learner,UUID proposal) {
        return execution(EXECUTION+" AND x.recommendation_id=?",learner,proposal);
    }

    private Execution byId(UUID learner,UUID id,boolean lock) {
        return execution(EXECUTION+" AND x.id=?"+(lock ? " FOR UPDATE OF x" : ""),learner,id);
    }

    private Execution execution(String sql,UUID learner,UUID id) {
        return jdbc.query(sql,(r,n) -> new Execution(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                r.getString(3),r.getString(4),r.getString(5),r.getString(6)),learner,id)
                .stream().findFirst().orElse(null);
    }

    private View view(Execution execution) {
        return new View(execution.id(),execution.proposal(),execution.status(),execution.timezone(),items(execution));
    }

    private List<Item> items(Execution execution) {
        return jdbc.query("""
                SELECT i.id,ri.position,m.source_content_id,i.source_attempt_id,i.status
                FROM learning_intelligence.execution_item i
                JOIN learning_intelligence.recommendation_item ri ON ri.id=i.recommendation_item_id
                JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id
                WHERE i.execution_id=? ORDER BY ri.position
                """,(r,n) -> new Item(r.getObject(1,UUID.class),r.getInt(2),r.getObject(3,UUID.class),
                r.getObject(4,UUID.class),r.getString(5)),execution.id());
    }

    private static void validateKey(String key) {
        if (key==null || !key.matches("[A-Za-z0-9._:-]{1,128}")) throw new IllegalArgumentException("INVALID_SIMULATION_START_REQUEST");
    }

    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Simulation starts require no ambient transaction");
        }
    }

    private static void one(int written) {
        if (written!=1) throw conflict("SIMULATION_START_CONFLICT");
    }

    private static IllegalStateException conflict(String code) {
        return new IllegalStateException(code);
    }

    private static String digest(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("SIMULATION_PLAYLIST_V1\n"+input).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Proposal(UUID id,String license,UUID release,String sourceHash,String bank,String scoring,
                            String status,int count,boolean startable,boolean published) {}
    private record Execution(UUID id,UUID proposal,String status,String timezone,String key,String hash) {}
}
