package com.lunchcatch.ops.scheduler;

/*
 * 묶음의 단계가 대상 일부만 처리하지 못했다는 실패다(#1544).
 * 이 예외로 끝난 단계는 FAILED 로 닫히고 묶음은 뒤 단계를 이어간다. 뒤 단계가 실패한 대상을 스스로 거를 때만 던진다.
 * cause 는 대상 하나의 실패다. 일시적 오류면 실행기가 그것을 보고 단계를 먼저 다시 돌린다.
 */
public class PartialStepFailureException extends RuntimeException {

    public PartialStepFailureException(String message, Throwable cause) {
        super(message, cause);
    }
}
