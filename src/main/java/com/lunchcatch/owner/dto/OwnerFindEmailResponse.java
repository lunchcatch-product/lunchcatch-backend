package com.lunchcatch.owner.dto;

import com.lunchcatch.global.logging.PiiMasker;
import com.lunchcatch.owner.entity.Owner;
import java.util.List;

public record OwnerFindEmailResponse(List<Account> accounts) {

    public static OwnerFindEmailResponse from(List<Owner> owners) {
        return new OwnerFindEmailResponse(owners.stream()
                .map(owner -> new Account(PiiMasker.maskEmail(owner.getEmail()), owner.canLogin()))
                .toList());
    }

    // 인증 없이 보는 응답이라 이메일을 가리고, 정지와 탈퇴를 구분하지 않는다.
    public record Account(String email, boolean canLogin) { }
}
