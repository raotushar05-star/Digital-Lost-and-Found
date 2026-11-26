package com.lostandfound.service;

import com.lostandfound.dto.claim.ClaimCreateRequest;
import com.lostandfound.dto.claim.ClaimCreateResponse;
import com.lostandfound.dto.claim.ClaimDetailDto;
import com.lostandfound.dto.claim.ClaimSummaryDto;
import com.lostandfound.entity.*;
import com.lostandfound.entity.enums.CaseStatus;
import com.lostandfound.entity.enums.ClaimStatus;
import com.lostandfound.entity.enums.FoundItemVerificationStatus;
import com.lostandfound.entity.enums.LostItemStatus;
import com.lostandfound.entity.enums.NotificationType;
import com.lostandfound.exception.BadRequestException;
import com.lostandfound.exception.ConflictException;
import com.lostandfound.exception.ForbiddenException;
import com.lostandfound.exception.ResourceNotFoundException;
import com.lostandfound.mapper.ClaimMapper;
import com.lostandfound.repository.ClaimRepository;
import com.lostandfound.repository.FoundItemRepository;
import com.lostandfound.repository.LostItemRepository;
import com.lostandfound.security.StationAccess;
import com.lostandfound.security.UserPrincipal;
import com.lostandfound.repository.HandoverRecordRepository;
import com.lostandfound.entity.enums.CustodyStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.lostandfound.mapper.PhotoMapper;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Claim Management Module. A match never proves ownership on its own -
 * a claim, evidence, and an explicit police verification decision are required.
 */
@Service
@RequiredArgsConstructor
public class ClaimService {

    private final ClaimRepository claimRepository;
    private final FoundItemRepository foundItemRepository;
    private final LostItemRepository lostItemRepository;
    private final CaseService caseService;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final ClaimMapper claimMapper;
    private final HandoverRecordRepository handoverRecordRepository;
    private final PhotoMapper photoMapper;

    @Transactional
    public ClaimCreateResponse create(UUID foundItemId, User claimant, ClaimCreateRequest request) {
        FoundItem foundItem = foundItemRepository.findById(foundItemId)
                .orElseThrow(() -> new ResourceNotFoundException("Found item not found: " + foundItemId));
        if (foundItem.getVerificationStatus() != FoundItemVerificationStatus.VERIFIED) {
            throw new BadRequestException("This item has not yet been verified by police and cannot be claimed");
        }
        if (foundItem.getCustodyStatus() != CustodyStatus.IN_CUSTODY) {
            throw new BadRequestException("This item is no longer in police custody and cannot be claimed");
        }
        boolean hasActiveClaim = claimRepository.findByFoundItem_FoundItemIdOrderByCreatedAtDesc(foundItemId).stream()
                .anyMatch(c -> c.getClaimant().getUserId().equals(claimant.getUserId())
                        && (c.getStatus() == ClaimStatus.PENDING
                                || c.getStatus() == ClaimStatus.UNDER_VERIFICATION
                                || c.getStatus() == ClaimStatus.DISPUTED));
        if (hasActiveClaim) {
            throw new ConflictException(
                    "You already have an active claim on this item. Wait for it to be resolved before submitting another.");
        }

        LostItem lostItem = null;
        if (request.getLostItemId() != null) {
            lostItem = lostItemRepository.findById(request.getLostItemId())
                    .orElseThrow(
                            () -> new ResourceNotFoundException("Lost item not found: " + request.getLostItemId()));
            if (!lostItem.getOwner().getUserId().equals(claimant.getUserId())) {
                throw new ForbiddenException("You can only reference your own lost-item reports in a claim");
            }
            if (lostItem.getStatus() == LostItemStatus.WITHDRAWN
                    || lostItem.getStatus() == LostItemStatus.RESOLVED
                    || lostItem.getStatus() == LostItemStatus.RETURNED) {
                throw new BadRequestException(
                        "That lost-item report is already closed and cannot be linked to a claim");
            }
        }

        Claim claim = Claim.builder()
                .foundItem(foundItem)
                .claimant(claimant)
                .lostItem(lostItem)
                .claimDetails(request.getClaimDetails())
                .status(ClaimStatus.PENDING)
                .build();
        claim = claimRepository.save(claim);

        caseService.findAndTransition(foundItem, CaseStatus.CLAIM_SUBMITTED, claimant, "Ownership claim submitted");
        if (lostItem != null) {
            lostItem.setStatus(LostItemStatus.CLAIM_SUBMITTED);
            lostItemRepository.save(lostItem);
            caseService.findAndTransition(lostItem, CaseStatus.CLAIM_SUBMITTED, claimant, "Ownership claim submitted");
        }

        notificationService.notify(claimant, NotificationType.CLAIM_SUBMITTED,
                "Your claim was submitted",
                "Your ownership claim is under review by police. You will receive updates as the case progresses.",
                null, null);

        if (foundItem.getFoundReport() != null && foundItem.getFoundReport().getFinder() != null) {
            notificationService.notify(foundItem.getFoundReport().getFinder(), NotificationType.CLAIM_SUBMITTED,
                    "A claim was submitted for your found item",
                    "Someone has reported ownership of an item you found. Please check the case details for updates.",
                    null, null);
        }

        auditService.log(claimant, "CLAIM_SUBMITTED", "Claim", claim.getClaimId());

        return ClaimCreateResponse.builder()
                .claimId(claim.getClaimId())
                .status(claim.getStatus().name())
                .message("Claim submitted successfully")
                .build();
    }

    @Transactional(readOnly = true)
    public ClaimDetailDto getById(UUID claimId, UserPrincipal principal) {
        Claim claim = getEntityById(claimId);
        assertCanView(claim, principal);
        ClaimDetailDto dto = claimMapper.toDetailDto(claim);
        dto.setHandoverRecorded(handoverRecordRepository.findByClaim_ClaimId(claimId).isPresent());
        boolean police = StationAccess.isPoliceStaff(principal) || StationAccess.isSystemAdmin(principal);
        if (police && claim.getLostItem() != null) {
            dto.setLostItemPhotos(photoMapper.toDtoList(claim.getLostItem().getPhotos()));
        }
        return dto;
    }

    @Transactional(readOnly = true)
    public List<ClaimSummaryDto> getClaimsForFoundItem(UUID foundItemId, UserPrincipal principal) {
        assertPolice(principal);
        FoundItem foundItem = foundItemRepository.findById(foundItemId)
                .orElseThrow(() -> new ResourceNotFoundException("Found item not found: " + foundItemId));
        StationAccess.assertOwnStation(principal, foundItem.getStation());
        return claimRepository.findByFoundItem_FoundItemIdOrderByCreatedAtDesc(foundItemId).stream()
                .map(claimMapper::toSummaryDto)
                .collect(Collectors.toList());
    }

    public Claim getEntityById(UUID claimId) {
        return claimRepository.findById(claimId)
                .orElseThrow(() -> new ResourceNotFoundException("Claim not found: " + claimId));
    }

    public void assertCanView(Claim claim, UserPrincipal principal) {
        if (claim.getClaimant().getUserId().equals(principal.getUserId()))
            return;
        boolean isPolice = "POLICE_OFFICER".equals(principal.getRole()) || "POLICE_ADMIN".equals(principal.getRole())
                || "SYSTEM_ADMIN".equals(principal.getRole());
        if (!isPolice) {
            throw new ForbiddenException("You do not have permission to view this claim");
        }
        StationAccess.assertOwnStation(principal, claim.getFoundItem().getStation());
    }

    private void assertPolice(UserPrincipal principal) {
        boolean isPolice = "POLICE_OFFICER".equals(principal.getRole()) || "POLICE_ADMIN".equals(principal.getRole())
                || "SYSTEM_ADMIN".equals(principal.getRole());
        if (!isPolice) {
            throw new ForbiddenException("This action is restricted to police personnel");
        }
    }
}