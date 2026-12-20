package com.lunchcatch.ops.scheduler;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;

/*
 * 대상(캠페인, 점주)마다 따로 커밋하는 단계가 실패한 대상을 모은다. 나머지를 마저 처리한 뒤 단계를 실패시키려고 쓴다(#1544).
 */
public final class TargetFailures {

    private final Set<Long> targetIds = new LinkedHashSet<>();
    private RuntimeException cause;

    /*
     * DB 나 Valkey 에 닿지 못한 실패는 모으지 않고 그대로 던진다.
     * 남은 대상도 모두 실패하고, 대상마다 제한 시간을 기다려 단계가 끝나지 않는다.
     */
    public void add(Long targetId, RuntimeException failure) {
        if (failure instanceof CannotCreateTransactionException || failure instanceof DataAccessResourceFailureException
                || failure instanceof QueryTimeoutException) {
            throw failure;
        }
        targetIds.add(targetId);
        // 일시적 오류가 하나라도 있으면 그것을 원인으로 남겨 자동 재실행이 돌게 한다
        if (cause == null || !TransientFailures.isTransient(cause) && TransientFailures.isTransient(failure)) {
            cause = failure;
        }
    }

    public boolean isEmpty() {
        return targetIds.isEmpty();
    }

    public boolean contains(Long targetId) {
        return targetIds.contains(targetId);
    }

    public Collection<Long> targetIds() {
        return Collections.unmodifiableSet(targetIds);
    }

    // 실패한 대상이 없으면 null 이다
    public RuntimeException cause() {
        return cause;
    }
}
