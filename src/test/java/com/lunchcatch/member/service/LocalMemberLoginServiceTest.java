package com.lunchcatch.member.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lunchcatch.member.contract.MemberStatus;
import com.lunchcatch.member.entity.Member;
import com.lunchcatch.member.repository.MemberRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LocalMemberLoginServiceTest {

    private final MemberRepository members = mock(MemberRepository.class);
    private final MemberTokenService tokens = mock(MemberTokenService.class);
    private final LocalMemberLoginService service = new LocalMemberLoginService(members, tokens);

    private Member memberWith(MemberStatus status) {
        Member member = mock(Member.class);
        when(member.getStatus()).thenReturn(status);
        return member;
    }

    @Test
    void 활성_회원의_토큰을_발급한다() {
        Member member = memberWith(MemberStatus.ACTIVE);
        var pair = new MemberTokenService.TokenPair("access", "refresh", 1L);
        when(members.findById(1L)).thenReturn(Optional.of(member));
        when(tokens.issue(member)).thenReturn(pair);

        assertThat(service.issueFor(1L)).contains(pair);
    }

    @Test
    void 없거나_정지_회원이면_비어_있다() {
        Member suspended = memberWith(MemberStatus.SUSPENDED);
        when(members.findById(2L)).thenReturn(Optional.empty());
        when(members.findById(3L)).thenReturn(Optional.of(suspended));

        assertThat(service.issueFor(2L)).isEmpty();
        assertThat(service.issueFor(3L)).isEmpty();
    }
}
