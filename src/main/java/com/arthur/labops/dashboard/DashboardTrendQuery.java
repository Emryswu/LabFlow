package com.arthur.labops.dashboard;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;

import org.springframework.stereotype.Component;

/**
 * 只加载时间窗口内各行的时间戳列，让 {@link DailyBuckets} 按天计数时不必加载整个实体。
 * 窗口有上限（两周），返回的行数也就有上限。
 */
@Component
class DashboardTrendQuery {

    private final EntityManager entityManager;

    DashboardTrendQuery(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    <T> List<Instant> timestamps(Class<T> entity, String timeField, Instant from, Instant to, Filter<T> filter) {
        CriteriaBuilder builder = entityManager.getCriteriaBuilder();
        CriteriaQuery<Instant> query = builder.createQuery(Instant.class);
        Root<T> root = query.from(entity);
        Path<Instant> time = root.get(timeField);
        List<Predicate> predicates = new ArrayList<>();
        predicates.add(builder.greaterThanOrEqualTo(time, from));
        predicates.add(builder.lessThan(time, to));
        predicates.addAll(filter.predicates(root, builder));
        query.select(time).where(predicates.toArray(Predicate[]::new));
        return entityManager.createQuery(query).getResultList();
    }

    /** 在时间窗口之外追加的条件，例如“只看我自己的预约”。 */
    @FunctionalInterface
    interface Filter<T> {

        List<Predicate> predicates(Root<T> root, CriteriaBuilder builder);

        static <T> Filter<T> none() {
            return (root, builder) -> List.of();
        }
    }
}
