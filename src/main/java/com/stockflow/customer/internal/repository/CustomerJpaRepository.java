package com.stockflow.customer.internal.repository;

import com.stockflow.customer.internal.entity.CustomerJpaEntity;
import com.stockflow.common.persistence.BaseJpaRepository;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data repository for {@link CustomerJpaEntity}.
 *
 * <p>STARTER STUB. CRUD and {@code Specification} queries come from {@link BaseJpaRepository}.
 * Add derived finders (e.g. {@code Optional<CustomerJpaEntity> findByEmail(String)}) as the
 * service needs them. Package-private on purpose: other modules reach customers through
 * {@code CustomerService}, never through this repository.</p>
 */
interface CustomerJpaRepository extends BaseJpaRepository<CustomerJpaEntity> {

    /** {@code [id, fullName]} of each of these customers, in one query. */
    @org.springframework.data.jpa.repository.Query("select c.id, c.fullName from CustomerJpaEntity c where c.id in :ids")
    java.util.List<Object[]> findNames(@Param("ids") java.util.Collection<UUID> ids);

    /** {@code [id, fullName, taxCode]} of each of these customers, in one query. */
    @org.springframework.data.jpa.repository.Query(
            "select c.id, c.fullName, c.taxCode from CustomerJpaEntity c where c.id in :ids")
    java.util.List<Object[]> findLabels(@Param("ids") java.util.Collection<UUID> ids);
    /** {@code [id, salesOwnerId, salesOwnerState, salesOwnerSince]} of each of these customers, in one query. */
    @org.springframework.data.jpa.repository.Query("select c.id, c.salesOwnerId, c.salesOwnerState, c.salesOwnerSince "
            + "from CustomerJpaEntity c where c.id in :ids")
    java.util.List<Object[]> findSalesOwners(@Param("ids") java.util.Collection<UUID> ids);

    /** Everyone some customer is ASSIGNED to, each once. */
    @org.springframework.data.jpa.repository.Query("select distinct c.salesOwnerId from CustomerJpaEntity c "
            + "where c.salesOwnerState = com.stockflow.customer.api.SalesOwnerState.ASSIGNED "
            + "and c.salesOwnerId is not null")
    java.util.List<UUID> findAssignedOwnerIds();

    /**
     * {@code [id, salesOwnerId, salesOwnerState, salesOwnerSince]} of every customer not ASSIGNED, or ASSIGNED to one
     * of {@code ownerIds}.
     */
    @org.springframework.data.jpa.repository.Query("select c.id, c.salesOwnerId, c.salesOwnerState, c.salesOwnerSince "
            + "from CustomerJpaEntity c "
            + "where c.salesOwnerState <> com.stockflow.customer.api.SalesOwnerState.ASSIGNED "
            + "or c.salesOwnerId in :ownerIds")
    java.util.List<Object[]> findSalesOwnersUnassignedOrOf(@Param("ownerIds") java.util.Collection<UUID> ownerIds);

    /** {@code [id, salesOwnerId, salesOwnerState, salesOwnerSince]} of every customer not ASSIGNED. */
    @org.springframework.data.jpa.repository.Query("select c.id, c.salesOwnerId, c.salesOwnerState, c.salesOwnerSince "
            + "from CustomerJpaEntity c "
            + "where c.salesOwnerState <> com.stockflow.customer.api.SalesOwnerState.ASSIGNED")
    java.util.List<Object[]> findSalesOwnersUnassigned();

    @org.springframework.data.jpa.repository.Query("select c.id from CustomerJpaEntity c "
            + "where c.salesOwnerId = :userId and c.salesOwnerState = :state order by c.id")
    java.util.List<UUID> findIdsOwnedBy(@Param("userId") UUID userId,
                                        @Param("state") com.stockflow.customer.api.SalesOwnerState state);

    /** The organisation {@code root} and its dependent units ({@code root-NNN}), in id order. */
    @org.springframework.data.jpa.repository.Query("select c.id from CustomerJpaEntity c "
            + "where c.taxCode = :root or c.taxCode like :branches order by c.id")
    java.util.List<UUID> findIdsWithTaxCodeRoot(@Param("root") String root, @Param("branches") String branches);

    /** The customers assigned to {@code userId} or waiting for an owner after they left. */
    @org.springframework.data.jpa.repository.Query("select count(c) from CustomerJpaEntity c "
            + "where c.salesOwnerId = :userId "
            + "and c.salesOwnerState <> com.stockflow.customer.api.SalesOwnerState.UNASSIGNED")
    long countOwnedBy(@Param("userId") UUID userId);
    Optional<CustomerJpaEntity> findByUserId(UUID userId);
    Optional<CustomerJpaEntity> findByEmailIgnoreCase(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from CustomerJpaEntity c where c.id = :id")
    Optional<CustomerJpaEntity> lockById(@Param("id") UUID id);

    /** Mirrors uk_customer_tax_code (V20261017000830): the code is another customer's, whatever its status. */
    @Query("""
            select count(c) > 0 from CustomerJpaEntity c
            where c.taxCode = :taxCode
              and (:exceptId is null or c.id <> :exceptId)
            """)
    boolean existsTaxCode(@Param("taxCode") String taxCode, @Param("exceptId") UUID exceptId);

    @Query("select c.id from CustomerJpaEntity c where c.taxCode = :taxCode")
    Optional<UUID> findIdByTaxCode(@Param("taxCode") String taxCode);

    /** {@code [segmentId, count]} for every group that holds a customer. */
    @Query("select c.segmentId, count(c) from CustomerJpaEntity c where c.segmentId is not null group by c.segmentId")
    java.util.List<Object[]> countBySegment();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from CustomerJpaEntity c where c.userId = :userId")
    Optional<CustomerJpaEntity> lockByUserId(@Param("userId") UUID userId);
}
