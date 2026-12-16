package com.rover.agent.runtime.action;

import com.rover.agent.core.model.ActionCertification;
import com.rover.agent.core.model.ActionCertificationSubject;
import com.rover.agent.core.model.ActionEffectVerification;
import com.rover.agent.core.model.ActionShadowCandidate;
import com.rover.agent.core.model.ActionShadowRun;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.RemediationPlan;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.AgentAccess.Permission;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.repository.ActionCertificationRepository;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import com.rover.agent.runtime.verification.ActionEffectVerificationService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * 影子评估、自动执行健康门与版本组合认证（颁发、续期、撤销）协调器。
 */
final class ActionCertificationCoordinator {

    private static final String FINGERPRINT_PATTERN = "[0-9a-f]{64}";
    private static final String EVIDENCE_GATE_SOURCE = "RULE_EVIDENCE_GATE";
    private static final int MIN_CERTIFICATION_RUNS = 3;
    private static final int MAX_CERTIFICATION_RUNS = 100;
    private static final long MIN_CERTIFICATION_LIFETIME_MILLIS = 60_000L;
    private static final long MAX_CERTIFICATION_LIFETIME_MILLIS = Duration.ofDays(30).toMillis();

    private final AgentActionRepository actions;
    private final AgentSessionRepository sessions;
    private final RouteControlPort control;
    private final AgentAccess access;
    private final ActionEffectVerificationService effectVerification;
    private final ActionCertificationRepository certifications;
    private final ActionShadowAssessmentService shadowAssessments;
    private final BooleanSupplier durableReady;
    private final ActionAccessSupport support;

    ActionCertificationCoordinator(AgentActionRepository actions, AgentSessionRepository sessions,
                                   RouteControlPort control, AgentAccess access,
                                   ActionEffectVerificationService effectVerification,
                                   ActionCertificationRepository certifications,
                                   ActionShadowAssessmentService shadowAssessments,
                                   BooleanSupplier durableReady, ActionAccessSupport support) {
        this.actions = actions;
        this.sessions = sessions;
        this.control = control;
        this.access = access;
        this.effectVerification = effectVerification;
        this.certifications = certifications;
        this.shadowAssessments = shadowAssessments;
        this.durableReady = durableReady;
        this.support = support;
    }

    ActionShadowRun assessShadow(String actionId, String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        if (shadowAssessments == null || !shadowAssessments.ready() || !durableReady.getAsBoolean()) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST,
                    "影子评估要求可用的持久存储");
        }
        AgentAction action = actions.find(actionId)
                .filter(candidate -> sessions.find(candidate.sessionId()).filter(support::inScope).isPresent())
                .orElseThrow(() -> new ActionRequestException(ActionRequestException.Code.NOT_FOUND,
                        "管理范围内的变更不存在"));
        if (action.status() != ActionStatus.PENDING_APPROVAL
                && action.status() != ActionStatus.PRECONDITION_FAILED) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "只允许对未执行或预检失败的候选计划运行影子评估");
        }
        return shadowAssessments.assess(actionId, actor);
    }

    List<ActionShadowCandidate> shadowCandidates(String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        return sessions.listAll().stream()
                .filter(support::inScope)
                .flatMap(session -> actions.bySession(session.sessionId()).stream())
                .filter(action -> action.plan() != null
                        && (action.status() == ActionStatus.PENDING_APPROVAL
                                || action.status() == ActionStatus.PRECONDITION_FAILED))
                .filter(action -> EVIDENCE_GATE_SOURCE.equals(action.plan().provenance().source()))
                .filter(action -> action.plan().verificationSpec().mode()
                        == RemediationPlan.VerificationMode.BUSINESS_EFFECT)
                .map(this::toShadowCandidate)
                .toList();
    }

    List<ActionCertification> certifications(String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        if (certifications == null || !durableReady.getAsBoolean()) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST, "认证持久存储不可用");
        }
        if (control.resourceScope() == null) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST, "管理范围未配置");
        }
        return certifications.current(control.resourceScope()).stream()
                .filter(cert -> Objects.equals(control.controlTargetId(), cert.subject().controlTargetId()))
                .toList();
    }

    /**
     * Fail closed when the live effect result for this exact certified combination is bad or unavailable.
     * Shadow-only evidence is still the certification basis; once actions run, their outcomes add a runtime gate.
     */
    boolean autonomyHealthAllows(AgentAction action) {
        // Legacy unmanaged constructors are retained for deterministic domain tests.
        if (certifications == null) {
            return !access.managed();
        }
        if (action == null
                || action.plan() == null
                || effectVerification == null
                || !durableReady.getAsBoolean()
                || action.resourceRef() == null
                || action.plan().verificationSpec().mode() != RemediationPlan.VerificationMode.BUSINESS_EFFECT
                || !EVIDENCE_GATE_SOURCE.equals(action.plan().provenance().source())) {
            return false;
        }
        try {
            ActionCertificationSubject subject = ActionCertificationSubject.from(action.plan());
            ActionCertification certification = certifications.current(subject.fingerprint())
                    .filter(value -> value.current(subject, System.currentTimeMillis()))
                    .orElse(null);
            if (certification == null
                    || !Objects.equals(control.controlTargetId(), subject.controlTargetId())
                    || !Objects.equals(control.resourceScope(), subject.scope())) {
                return false;
            }
            if (!shadowSamplesMatchCertification(subject, certification)) {
                return false;
            }
            if (isActiveOrUnsettled(action.status())) {
                return false;
            }
            if (hasUnhealthyPreviousAction(action)) {
                return false;
            }
            if (appliedAndNotRecovered(action)) {
                return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    List<ActionShadowRun> shadowRuns(String fingerprint, String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        if (certifications == null
                || !durableReady.getAsBoolean()
                || control.resourceScope() == null
                || fingerprint == null
                || !fingerprint.matches(FINGERPRINT_PATTERN)) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST, "认证范围无效");
        }
        List<ActionShadowRun> runs = certifications.recentShadowRuns(fingerprint, 20);
        if (runs.stream().anyMatch(run -> !inControlScope(run.subject()))) {
            throw new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "认证范围不存在");
        }
        return runs;
    }

    ActionCertification currentCertification(ActionCertificationSubject subject, String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        if (certifications == null
                || !durableReady.getAsBoolean()
                || subject == null
                || !inControlScope(subject)) {
            throw new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "认证范围不存在");
        }
        ActionCertification current = certifications.current(subject.fingerprint()).orElseThrow(() ->
                new ActionRequestException(ActionRequestException.Code.NOT_FOUND,
                        "当前版本组合没有有效认证；请重新影子评估"));
        if (!inControlScope(current.subject())) {
            throw new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "认证范围不存在");
        }
        List<ActionShadowRun> latestRuns = certifications.recentShadowRuns(subject.fingerprint(), 100);
        if (latestRuns.stream().anyMatch(run -> run.outcome() == ActionShadowRun.Outcome.FAIL
                && run.observedAtMillis() > current.updatedAtMillis())) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "新影子评估已失败，认证暂停，需人工重新评估");
        }
        List<String> sampleRuns = latestRuns.stream()
                .filter(run -> run.observedAtMillis() <= current.updatedAtMillis())
                .limit(current.passingRuns())
                .map(ActionShadowRun::runId)
                .sorted()
                .toList();
        boolean sampleMismatch = sampleRuns.size() != current.passingRuns()
                || latestRuns.stream()
                        .filter(run -> sampleRuns.contains(run.runId()))
                        .anyMatch(run -> run.outcome() != ActionShadowRun.Outcome.PASS);
        if (sampleMismatch) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "认证绑定的评估样本已变化，需重新认证");
        }
        String sampleHash = sha256Hex(String.join("|", sampleRuns));
        if (!current.current(subject, System.currentTimeMillis(), sampleHash)) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "认证绑定的评估版本已过期，需重新认证");
        }
        return current;
    }

    ActionCertification certify(String fingerprint, int requiredRuns, long lifetimeMillis,
                                long expectedVersion, String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        validateCertificationSample(fingerprint, requiredRuns);
        List<ActionShadowRun> runs = certifications.recentShadowRuns(fingerprint, 100).stream()
                .limit(requiredRuns)
                .toList();
        ActionCertificationSubject subject = runs.get(0).subject();
        long now = Math.max(System.currentTimeMillis(),
                runs.stream().mapToLong(ActionShadowRun::observedAtMillis).max().orElse(0L) + 1);
        ActionCertification current = certifications.current(fingerprint).orElse(null);
        long expected = current == null ? 0 : current.version();
        if (expected != expectedVersion) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, "认证版本已变化，请刷新后重试");
        }
        String sampleHash = certificationSampleHash(fingerprint, requiredRuns);
        ActionCertification next = new ActionCertification(subject, expected + 1,
                ActionCertification.State.ACTIVE, runs.size(), sampleHash, actor, now,
                now + certificationLifetime(lifetimeMillis), actor, now);
        try {
            return certifications.save(next, expected);
        } catch (IllegalStateException conflict) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "认证已被并发更新，请刷新后重试");
        }
    }

    ActionCertification renewCertification(String fingerprint, long expectedVersion, int requiredRuns,
                                           long lifetimeMillis, String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        if (certifications == null
                || !durableReady.getAsBoolean()
                || fingerprint == null
                || !fingerprint.matches(FINGERPRINT_PATTERN)) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST, "认证存储或范围无效");
        }
        ActionCertification current = certifications.current(fingerprint).orElseThrow(() ->
                new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "认证不存在"));
        if (!inControlScope(current.subject()) || current.version() != expectedVersion) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, "认证版本或管理范围已变化");
        }
        validateCertificationSample(fingerprint, requiredRuns);
        long now = Math.max(System.currentTimeMillis(),
                certifications.recentShadowRuns(fingerprint, 100).stream()
                        .mapToLong(ActionShadowRun::observedAtMillis)
                        .max()
                        .orElse(0L) + 1);
        String sampleHash = certificationSampleHash(fingerprint, requiredRuns);
        ActionCertification next = new ActionCertification(current.subject(), current.version() + 1,
                ActionCertification.State.ACTIVE, requiredRuns, sampleHash, current.issuedBy(),
                current.issuedAtMillis(), now + certificationLifetime(lifetimeMillis), actor, now);
        try {
            return certifications.save(next, expectedVersion);
        } catch (IllegalStateException conflict) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, "认证已被并发更新");
        }
    }

    ActionCertification revokeCertification(String fingerprint, long expectedVersion, String actor) {
        access.require(actor, Permission.POLICY_ADMIN);
        if (certifications == null
                || !durableReady.getAsBoolean()
                || control.resourceScope() == null
                || fingerprint == null
                || !fingerprint.matches(FINGERPRINT_PATTERN)) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST, "认证范围无效");
        }
        ActionCertification current = certifications.current(fingerprint).orElseThrow(() ->
                new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "认证不存在"));
        if (!inControlScope(current.subject())) {
            throw new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "认证范围不存在");
        }
        if (current.version() != expectedVersion) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, "认证版本已变化");
        }
        long now = Math.max(System.currentTimeMillis(),
                certifications.recentShadowRuns(fingerprint, 100).stream()
                        .mapToLong(ActionShadowRun::observedAtMillis)
                        .max()
                        .orElse(0L) + 1);
        try {
            return certifications.save(current.revoke(actor, now), expectedVersion);
        } catch (IllegalStateException conflict) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "认证版本已变化，请刷新后重试");
        }
    }

    private ActionShadowCandidate toShadowCandidate(AgentAction action) {
        ActionCertificationSubject subject = ActionCertificationSubject.from(action.plan());
        List<ActionShadowRun> runs = certifications == null
                ? List.of()
                : certifications.recentShadowRuns(subject.fingerprint(), 100);
        long distinctVersions = runs.stream()
                .filter(run -> run.outcome() == ActionShadowRun.Outcome.PASS)
                .map(run -> run.planHash() + "@" + run.planVersion())
                .distinct()
                .count();
        boolean eligible = runs.size() >= MIN_CERTIFICATION_RUNS
                && runs.stream().limit(MIN_CERTIFICATION_RUNS)
                        .allMatch(run -> run.outcome() == ActionShadowRun.Outcome.PASS)
                && runs.stream().limit(MIN_CERTIFICATION_RUNS)
                        .map(run -> run.planHash() + "@" + run.planVersion())
                        .distinct()
                        .count() >= 2;
        return new ActionShadowCandidate(action, subject, runs.stream().limit(20).toList(),
                (int) distinctVersions, eligible);
    }

    private boolean shadowSamplesMatchCertification(ActionCertificationSubject subject,
                                                    ActionCertification certification) {
        List<ActionShadowRun> latestShadow = certifications.recentShadowRuns(subject.fingerprint(), 100);
        boolean recentFailure = latestShadow.stream()
                .anyMatch(run -> run.outcome() == ActionShadowRun.Outcome.FAIL
                        && run.observedAtMillis() > certification.updatedAtMillis());
        if (recentFailure) {
            return false;
        }
        List<ActionShadowRun> sampledRuns = latestShadow.stream()
                .filter(run -> run.observedAtMillis() <= certification.updatedAtMillis())
                .limit(certification.passingRuns())
                .toList();
        if (sampledRuns.size() != certification.passingRuns()
                || sampledRuns.stream().anyMatch(run -> run.outcome() != ActionShadowRun.Outcome.PASS)) {
            return false;
        }
        String sample = sampledRuns.stream()
                .map(ActionShadowRun::runId)
                .sorted()
                .collect(Collectors.joining("|"));
        return certification.current(subject, System.currentTimeMillis(), sha256Hex(sample));
    }

    private boolean hasUnhealthyPreviousAction(AgentAction action) {
        for (Session session : sessions.listAll()) {
            if (!support.inScope(session)) {
                continue;
            }
            for (AgentAction previous : actions.bySession(session.sessionId())) {
                if (!sameCertifiedAutonomyTarget(previous, action)) {
                    continue;
                }
                if (isActiveOrUnsettled(previous.status()) || appliedAndNotRecovered(previous)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean sameCertifiedAutonomyTarget(AgentAction previous, AgentAction action) {
        return !previous.actionId().equals(action.actionId())
                && previous.plan() != null
                && Objects.equals(previous.resourceRef(), action.resourceRef())
                && Objects.equals(previous.routeId(), action.routeId())
                && Objects.equals(previous.serviceName(), action.serviceName())
                && Objects.equals(previous.group(), action.group())
                && Objects.equals(previous.plan().provenance().policyVersion(),
                        action.plan().provenance().policyVersion())
                && previous.plan().riskAssessment().approvalMode() == RemediationPlan.ApprovalMode.PREAUTHORIZED;
    }

    private static boolean isActiveOrUnsettled(ActionStatus status) {
        return status == ActionStatus.UNCERTAIN
                || status == ActionStatus.RECONCILING
                || status == ActionStatus.VERIFYING
                || status == ActionStatus.EXECUTING
                || status == ActionStatus.QUEUED
                || status == ActionStatus.ROLLING_BACK
                || status == ActionStatus.ROLLBACK_QUEUED;
    }

    private boolean appliedAndNotRecovered(AgentAction action) {
        boolean applied = action.status() == ActionStatus.SUCCESS
                || (action.status() == ActionStatus.FAILED && action.appliedRevision() != null);
        return applied && !recovered(action);
    }

    private boolean recovered(AgentAction action) {
        ActionEffectVerification verification = effectVerification.repository()
                .find(action.actionId(), ActionEffectVerification.Phase.APPLY)
                .orElse(null);
        return verification != null
                && verification.state() == ActionEffectVerification.State.COMPLETE
                && verification.outcome() == ActionEffectVerification.Outcome.RECOVERED;
    }

    private boolean inControlScope(ActionCertificationSubject subject) {
        return control.resourceScope() != null
                && control.resourceScope().equals(subject.scope())
                && Objects.equals(control.controlTargetId(), subject.controlTargetId());
    }

    private void validateCertificationSample(String fingerprint, int requiredRuns) {
        if (certifications == null
                || !durableReady.getAsBoolean()
                || control.resourceScope() == null
                || fingerprint == null
                || !fingerprint.matches(FINGERPRINT_PATTERN)
                || requiredRuns < MIN_CERTIFICATION_RUNS
                || requiredRuns > MAX_CERTIFICATION_RUNS) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST, "认证门槛或持久存储无效");
        }
        List<ActionShadowRun> runs = certifications.recentShadowRuns(fingerprint, requiredRuns);
        boolean invalid = runs.size() < requiredRuns
                || runs.stream().anyMatch(run -> run.outcome() != ActionShadowRun.Outcome.PASS)
                || runs.stream().anyMatch(run -> !inControlScope(run.subject()))
                || runs.stream().map(run -> run.planHash() + "@" + run.planVersion()).distinct().count() < 2;
        if (invalid) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "最近影子评估不足、含失败或计划版本不足，不能认证");
        }
    }

    private String certificationSampleHash(String fingerprint, int requiredRuns) {
        List<ActionShadowRun> runs = certifications.recentShadowRuns(fingerprint, requiredRuns);
        String joined = runs.stream()
                .map(ActionShadowRun::runId)
                .sorted()
                .collect(Collectors.joining("|"));
        return sha256Hex(joined);
    }

    private static long certificationLifetime(long lifetimeMillis) {
        if (lifetimeMillis < MIN_CERTIFICATION_LIFETIME_MILLIS
                || lifetimeMillis > MAX_CERTIFICATION_LIFETIME_MILLIS) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST,
                    "认证有效期必须为 1 分钟到 30 天");
        }
        return lifetimeMillis;
    }

    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
