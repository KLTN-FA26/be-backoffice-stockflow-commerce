package com.stockflow.customer.internal.repository;

import com.stockflow.customer.internal.entity.AddressJpaEntity;
import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.customer.internal.domain.AddressType;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/**
 * Spring Data repository for {@link AddressJpaEntity}. STARTER STUB — see
 * {@link CustomerJpaRepository} for the conventions.
 */
interface AddressJpaRepository extends BaseJpaRepository<AddressJpaEntity> {
    List<AddressJpaEntity> findByCustomerIdOrderByCreatedAtAsc(UUID customerId);

    /** {@code [customerId, provinceName]} of the default address of this type of each of these customers. */
    @Query("select a.customerId, a.provinceName from AddressJpaEntity a "
            + "where a.customerId in :ids and a.type = :type and a.defaultAddress = true")
    List<Object[]> findDefaultProvinces(@Param("ids") java.util.Collection<UUID> ids, @Param("type") AddressType type);

    /** {@code [id, line1, wardName, provinceName]} of each of these addresses. */
    @Query("select a.id, a.line1, a.wardName, a.provinceName from AddressJpaEntity a where a.id in :ids")
    List<Object[]> findLabels(@Param("ids") java.util.Collection<UUID> ids);

    /**
     * A bulk update bypasses Hibernate, so any address already loaded keeps believing it is the
     * default and, being "unchanged", is never written back: the flag would be cleared in the
     * database and never set again. Hence {@code clearAutomatically}: the persistence context is
     * emptied so the caller reloads the rows and sets the flags it wants on fresh entities.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update AddressJpaEntity a set a.defaultAddress = false "
            + "where a.customerId = :customerId and a.type = :type and a.defaultAddress = true")
    int clearDefault(@Param("customerId") UUID customerId, @Param("type") AddressType type);
}
