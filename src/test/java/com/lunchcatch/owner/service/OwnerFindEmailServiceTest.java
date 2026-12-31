package com.lunchcatch.owner.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.owner.dto.OwnerFindEmailRequest;
import com.lunchcatch.owner.dto.OwnerFindEmailResponse.Account;
import com.lunchcatch.owner.entity.Owner;
import com.lunchcatch.owner.entity.OwnerStatus;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerException;
import com.lunchcatch.owner.exception.OwnerLimitExceededException;
import com.lunchcatch.owner.repository.OwnerRepository;
import com.lunchcatch.store.contract.StoreQueryService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class OwnerFindEmailServiceTest {
    private static final OwnerFindEmailRequest REQUEST = new OwnerFindEmailRequest("1234567890", "홍길동");

    private final StoreQueryService stores = mock(StoreQueryService.class);
    private final OwnerRepository owners = mock(OwnerRepository.class);
    private final OwnerFindEmailLimiter limiter = mock(OwnerFindEmailLimiter.class);
    private final OwnerFindEmailService service = new OwnerFindEmailService(stores, owners, limiter);

    @Test
    void 이메일을_가리고_정지나_탈퇴한_계정은_로그인할_수_없다고_알린다() {
        found(owner("hong.gildong@example.com", OwnerStatus.ACTIVE), owner("lunch@example.com", OwnerStatus.ONBOARDING),
                owner("stop@example.com", OwnerStatus.SUSPENDED), owner("gone@example.com", OwnerStatus.WITHDRAWN));

        assertThat(service.findEmail(REQUEST).accounts()).containsExactly(
                new Account("ho**********@example.com", true), new Account("lu***@example.com", true),
                new Account("st***@example.com", false), new Account("go***@example.com", false));
    }

    @Test
    void 맞는_계정이_없으면_없는_정보라고_답한다() {
        found();

        assertThatThrownBy(() -> service.findEmail(REQUEST)).isInstanceOfSatisfying(OwnerException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(OwnerErrorCode.ACCOUNT_NOT_FOUND));
    }

    @Test
    void 상한을_넘으면_찾지_않고_거절한다() {
        doThrow(new OwnerLimitExceededException(OwnerErrorCode.FIND_EMAIL_LIMITED, 60)).when(limiter).acquire("1234567890");

        assertThatThrownBy(() -> service.findEmail(REQUEST)).isInstanceOf(OwnerLimitExceededException.class);
        verifyNoInteractions(stores, owners);
    }

    private void found(Owner... result) {
        when(stores.findOwnerIdsByBusinessInfo("1234567890", "홍길동")).thenReturn(List.of(1L));
        when(owners.findAllById(List.of(1L))).thenReturn(List.of(result));
    }

    private static Owner owner(String email, OwnerStatus status) {
        Owner owner = Owner.create(email, "hash");
        ReflectionTestUtils.setField(owner, "status", status);
        return owner;
    }
}
