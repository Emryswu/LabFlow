package com.arthur.labops.equipment;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EquipmentRepository extends JpaRepository<Equipment, Long>, JpaSpecificationExecutor<Equipment> {

    boolean existsByCode(String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select equipment from Equipment equipment where equipment.id = :id")
    Optional<Equipment> findByIdForUpdate(@Param("id") Long id);

    long countByStatus(EquipmentStatus status);

    @Query("select equipment.id from Equipment equipment where equipment.status = :status order by equipment.id")
    List<Long> findIdsByStatus(@Param("status") EquipmentStatus status);

    /** 所有在用的类别（含已报废设备），不受列表筛选条件和分页影响。 */
    @Query("select distinct equipment.category from Equipment equipment order by equipment.category")
    List<String> findDistinctCategories();
}
