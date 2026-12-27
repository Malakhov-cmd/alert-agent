package com.invest.monitor.state;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TriggerCheckHistoryRepository extends JpaRepository<TriggerCheckHistory, Long> {

    Optional<TriggerCheckHistory> findFirstByIsinAndConditionTextAndRunModeOrderByCheckedAtDesc(
            String isin, String conditionText, String runMode);

    List<TriggerCheckHistory> findByIsinAndConditionTextOrderByCheckedAtDesc(
            String isin, String conditionText, Pageable pageable);
}
