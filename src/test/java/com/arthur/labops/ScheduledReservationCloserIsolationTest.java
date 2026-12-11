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
 * 定时关闭任务在自己的事务里运行：读预约的设备 id，等设备锁，然后同步设备状态。在
 * InnoDB REPEATABLE READ 下，第一次读就固定了快照，所以同步会漏掉持锁者在此期间确认
 * 的预约，可能把正在使用的设备标成空闲。每个这样的事务都必须用读已提交。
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
