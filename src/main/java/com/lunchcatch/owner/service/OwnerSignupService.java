package com.lunchcatch.owner.service;

import com.lunchcatch.global.exception.ConstraintViolations;
import com.lunchcatch.owner.dto.OwnerSignupRequest;
import com.lunchcatch.owner.dto.OwnerSignupResponse;
import com.lunchcatch.owner.entity.Owner;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerException;
import com.lunchcatch.owner.repository.OwnerRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OwnerSignupService {
    private final OwnerRepository ownerRepository;
    private final OwnerEmailCodeService emailCodeService;
    private final PasswordEncoder passwordEncoder;
    private final TransactionTemplate transactionTemplate;

    public OwnerSignupService(OwnerRepository ownerRepository,
                              OwnerEmailCodeService emailCodeService,
                              PasswordEncoder passwordEncoder,
                              PlatformTransactionManager transactionManager) {
        this.ownerRepository = ownerRepository;
        this.emailCodeService = emailCodeService;
        this.passwordEncoder = passwordEncoder;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public OwnerSignupResponse signup(OwnerSignupRequest request) {
        // 화면이 확인 API 를 거쳤는지 믿지 않고 다시 확인한다.
        emailCodeService.verify(request.email(), request.emailCode());
        if (ownerRepository.existsByEmail(request.email())) {
            throw new OwnerException(OwnerErrorCode.EMAIL_ALREADY_EXISTS);
        }

        // BCrypt 연산 중 DB 트랜잭션을 점유하지 않는다.
        String passwordHash = passwordEncoder.encode(request.password());
        Owner owner = Owner.create(request.email(), passwordHash);

        try {
            transactionTemplate.executeWithoutResult(status -> ownerRepository.saveAndFlush(owner));
        } catch (DataIntegrityViolationException e) {
            // 사전 중복 조회를 동시에 통과한 요청도 DB UNIQUE 제약으로 막는다.
            if (ConstraintViolations.isConstraintViolation(e, "uk_owner_email")) {
                throw new OwnerException(OwnerErrorCode.EMAIL_ALREADY_EXISTS);
            }
            throw e;
        }
        emailCodeService.discard(request.email(), request.emailCode());

        return new OwnerSignupResponse(owner.getEmail(), owner.getRole(), owner.getStatus());
    }
}