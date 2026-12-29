package com.ufo.ufo.domain.credit.application;

import com.ufo.ufo.domain.credit.dao.CreditTransactionRepository;
import com.ufo.ufo.domain.credit.dao.UnlockRepository;
import com.ufo.ufo.domain.credit.dao.projection.CreditTransactionHistory;
import com.ufo.ufo.domain.credit.domain.CreditTransaction;
import com.ufo.ufo.domain.credit.domain.CreditTransactionType;
import com.ufo.ufo.domain.credit.domain.Unlock;
import com.ufo.ufo.domain.credit.domain.UnlockType;
import com.ufo.ufo.domain.credit.exception.InsufficientCreditException;
import com.ufo.ufo.domain.credit.dto.response.CreditTransactionItemResponse;
import com.ufo.ufo.domain.credit.dto.response.CreditRulesResponse;
import com.ufo.ufo.domain.credit.dto.response.CreditTransactionsResponse;
import com.ufo.ufo.domain.credit.dto.response.CreditWalletResponse;
import com.ufo.ufo.domain.credit.policy.CreditPolicy;
import com.ufo.ufo.domain.user.application.UserService;
import com.ufo.ufo.domain.user.domain.User;
import com.ufo.ufo.global.observability.CreditMetrics;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.util.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditService {

    private static final int TRANSACTION_PAGE_SIZE = 20;

    private final UserService userService;
    private final CreditTransactionRepository creditTransactionRepository;
    private final UnlockRepository unlockRepository;

    public CreditWalletResponse getWallet(User user) {
        User loginUser = userService.getUserById(user.getId());
        return new CreditWalletResponse(loginUser.getBallBalance());
    }

    public CreditTransactionsResponse getTransactions(User user, String type, String reason, Integer page) {
        User loginUser = userService.getUserById(user.getId());
        int pageNumber = normalizePage(page);
        List<CreditTransactionItemResponse> items = creditTransactionRepository.findHistory(
                        loginUser.getId(),
                        normalizeFlow(type),
                        normalizeReason(reason),
                        PageRequest.of(pageNumber - 1, TRANSACTION_PAGE_SIZE)
                ).stream()
                .map(this::toTransactionItem)
                .toList();
        return new CreditTransactionsResponse(items, pageNumber);
    }

    public CreditRulesResponse getRules() {
        return new CreditRulesResponse(
                CreditPolicy.DAILY_MAX_EARN_BALLS,
                CreditPolicy.earnRules(),
                CreditPolicy.spendRules()
        );
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean purchaseUnlock(User user, Long patternId, UnlockType unlockType) {
        User loginUser = userService.getUserByIdForUpdate(user.getId());
        if (unlockRepository.findByUser_IdAndPatternIdAndType(loginUser.getId(), patternId, unlockType)
                .isPresent()) {
            return false;
        }
        int cost = resolveUnlockCost(unlockType);
        CreditMetrics.SPEND.attempted();
        validateEnoughBalance(loginUser, cost);
        addCredits(loginUser, -cost, resolveTransactionType(unlockType));
        unlockRepository.save(Unlock.builder()
                .user(loginUser)
                .patternId(patternId)
                .type(unlockType)
                .build());
        return true;
    }

    public boolean isUnlocked(Long userId, Long patternId, UnlockType unlockType) {
        return unlockRepository.existsByUser_IdAndPatternIdAndType(userId, patternId, unlockType);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void addCredits(User user, int amount, CreditTransactionType type) {
        CreditMetrics operation = amount > 0 ? CreditMetrics.EARN : CreditMetrics.SPEND;
        operation.attempted();
        User loginUser = userService.getUserByIdForUpdate(user.getId());
        int appliedAmount = resolveAppliedAmount(loginUser, amount, type);
        if (appliedAmount == 0) {
            return;
        }
        loginUser.addCredits(appliedAmount);
        saveTransaction(loginUser, appliedAmount, type);
        operation.saved();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void awardReferralBonus(User user, int amount) {
        addCredits(user, amount, CreditTransactionType.REFERRAL_BONUS);
    }

    private int resolveAppliedAmount(User user, int amount, CreditTransactionType type) {
        if (!requiresDailyCap(amount, type)) {
            return amount;
        }
        int remaining = calculateRemainingDailyEarnLimit(user);
        return capByRemainingLimit(amount, remaining);
    }

    private void saveTransaction(User user, int amount, CreditTransactionType type) {
        creditTransactionRepository.save(CreditTransaction.builder()
                .user(user)
                .amount(amount)
                .type(type)
                .build());
    }

    private boolean requiresDailyCap(int amount, CreditTransactionType type) {
        return amount > 0 && !type.isDailyLimitExempt();
    }

    private int calculateRemainingDailyEarnLimit(User user) {
        int earnedToday = getTodayEarnedAmount(user.getId());
        return Math.max(0, CreditPolicy.DAILY_MAX_EARN_BALLS - earnedToday);
    }

    private int getTodayEarnedAmount(Long userId) {
        LocalDate today = LocalDate.now();
        LocalDateTime from = today.atStartOfDay();
        LocalDateTime to = today.plusDays(1).atStartOfDay();
        return creditTransactionRepository.findDailyEarningsForUpdate(userId, from, to).stream()
                .mapToInt(CreditTransaction::getAmount)
                .sum();
    }

    private int capByRemainingLimit(int amount, int remaining) {
        return Math.min(amount, remaining);
    }

    private int normalizePage(Integer page) {
        if (page == null || page < 1) {
            return 1;
        }
        return page;
    }

    private String normalizeFlow(String type) {
        if (!StringUtils.hasText(type)) {
            return null;
        }
        String flow = type.toUpperCase(Locale.ROOT);
        return "EARN".equals(flow) || "SPEND".equals(flow) ? flow : null;
    }

    private String normalizeReason(String reason) {
        if (!StringUtils.hasText(reason)) {
            return null;
        }
        return CreditTransactionType.valueOf(reason.toUpperCase(Locale.ROOT)).name();
    }

    private CreditTransactionItemResponse toTransactionItem(CreditTransactionHistory transaction) {
        return new CreditTransactionItemResponse(
                "ct_" + transaction.getId(),
                transaction.getAmount() >= 0 ? "EARN" : "SPEND",
                Math.abs(transaction.getAmount()),
                transaction.getBalanceAfter(),
                transaction.getReason(),
                transaction.getCreatedAt()
        );
    }

    private int resolveUnlockCost(UnlockType unlockType) {
        return switch (unlockType) {
            case CHAT -> CreditPolicy.CHATROOM_ENTRY_COST_BALLS;
            case YARN_INFO -> CreditPolicy.ALT_YARN_VIEW_COST_BALLS;
        };
    }

    private CreditTransactionType resolveTransactionType(UnlockType unlockType) {
        return switch (unlockType) {
            case CHAT -> CreditTransactionType.CHATROOM_ENTRY;
            case YARN_INFO -> CreditTransactionType.ALT_YARN_VIEW;
        };
    }

    private void validateEnoughBalance(User user, int cost) {
        if (user.getBallBalance() < cost) {
            throw new InsufficientCreditException();
        }
    }
}
