package com.lunchcatch.owner.service;

import com.lunchcatch.owner.dto.OwnerFindEmailRequest;
import com.lunchcatch.owner.dto.OwnerFindEmailResponse;
import com.lunchcatch.owner.entity.Owner;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerException;
import com.lunchcatch.owner.repository.OwnerRepository;
import com.lunchcatch.store.contract.StoreQueryService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class OwnerFindEmailService {
    private final StoreQueryService stores;
    private final OwnerRepository owners;
    private final OwnerFindEmailLimiter limiter;

    public OwnerFindEmailResponse findEmail(OwnerFindEmailRequest request) {
        limiter.acquire(request.businessRegistrationNumber());
        List<Owner> found = owners.findAllById(stores.findOwnerIdsByBusinessInfo(
                request.businessRegistrationNumber(), request.representativeName()));
        if (found.isEmpty()) {
            throw new OwnerException(OwnerErrorCode.ACCOUNT_NOT_FOUND);
        }
        return OwnerFindEmailResponse.from(found);
    }
}
