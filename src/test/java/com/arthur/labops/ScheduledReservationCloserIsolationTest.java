package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.equipment.EquipmentStatusService;

/**
 * A scheduled closer runs in its own transaction, reads the reservation's
 * equipment id, waits for the equipment lock and then syncs the equipment
 * status. Under InnoDB REPEATABLE READ that first read pins a snapshot, so the
 * sync misses whatever the lock holder confirmed in the meantime and can mark an
 * equipment in use as available. Every such transaction must read committed.
 */
class ScheduledReservationCloserIsolationTest {

    @Test
    void everyOwnTransactionThatSyncsEquipmentReadsCommittedData() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));

        List<String> checked = new ArrayList<>();
        List<String> violations = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents("com.arthur.labops")) {
            Class<?> type = Class.forName(definition.getBeanClassName());
            if (!syncsEquipment(type)) {
                continue;
            }
            for (Method method : type.getDeclaredMethods()) {
                Transactional transactional = method.getAnnotation(Transactional.class);
                if (transactional == null || transactional.propagation() != Propagation.REQUIRES_NEW) {
                    continue;
                }
                String name = type.getSimpleName() + "." + method.getName();
                checked.add(name);
                if (transactional.isolation() != Isolation.READ_COMMITTED) {
                    violations.add(name);
                }
            }
        }

        assertThat(checked)
                .as("the scan must find the scheduled closers, or this guard checks nothing")
                .contains("ReservationCompletionService.completeIfEnded",
                        "ReservationExpirationService.expireIfPending",
                        "ReservationPaymentTimeoutService.closeIfPaymentWindowElapsed");
        assertThat(violations)
                .as("REQUIRES_NEW transactions that sync equipment status without READ_COMMITTED")
                .isEmpty();
    }

    private static boolean syncsEquipment(Class<?> type) {
        for (Field field : type.getDeclaredFields()) {
            if (EquipmentStatusService.class.isAssignableFrom(field.getType())) {
                return true;
            }
        }
        return false;
    }
}
