package com.lunchcatch.member.service;

import com.lunchcatch.member.contract.MemberStatus;
import com.lunchcatch.member.repository.MemberRepository;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/*
 * 로컬에서 카카오 없이 그 회원의 토큰을 발급한다(LocalMemberLoginController). local 프로필에서만 뜬다.
 * 활성 회원이 아니면 비어 있다.
 */
@Service
@Profile("local")
@RequiredArgsConstructor
public class LocalMemberLoginService {

    private final MemberRepository memberRepository;
    private final MemberTokenService memberTokenService;

    public Optional<MemberTokenService.TokenPair> issueFor(long memberId) {
        return memberRepository.findById(memberId)
                .filter(member -> member.getStatus() == MemberStatus.ACTIVE)
                .map(memberTokenService::issue);
    }
}
