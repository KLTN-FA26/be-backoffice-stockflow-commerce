package com.stockflow.customer.internal.repository;

import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.customer.internal.domain.Customer;
import com.stockflow.customer.internal.domain.CustomerAddress;
import com.stockflow.customer.internal.entity.AddressJpaEntity;
import com.stockflow.customer.internal.entity.CustomerJpaEntity;

import java.util.List;

final class CustomerPersistenceMapper {

    private CustomerPersistenceMapper() {
    }

    static Customer toDomain(CustomerJpaEntity entity, List<AddressJpaEntity> addresses) {
        return new Customer(entity.getId(), entity.getUserId(), entity.getFullName(), entity.getEmail(),
                entity.getPhone(), entity.getTaxCode(), entity.getSegmentId(), entity.getStatus(),
                addresses.stream().map(CustomerPersistenceMapper::toDomain).toList(), salesOwnerOf(entity),
                entity.getVersion(), entity.getCreatedAt());
    }

    static com.stockflow.customer.internal.domain.SalesOwner salesOwnerOf(CustomerJpaEntity entity) {
        return new com.stockflow.customer.internal.domain.SalesOwner(entity.getSalesOwnerId(),
                entity.getSalesOwnerState(), entity.getSalesOwnerSince());
    }

    static CustomerAddress toDomain(AddressJpaEntity entity) {
        return new CustomerAddress(entity.getId(), entity.getType(), entity.getRecipientName(),
                entity.getPhone(), entity.getLine1(), entity.getLine2(), entity.getWardCode(),
                entity.getWardName(), entity.getProvinceCode(), entity.getProvinceName(),
                entity.getCountryCode(), entity.getPostalCode(), entity.isDefaultAddress(),
                entity.getVersion(), entity.getGeo());
    }

    static CustomerJpaEntity toNewEntity(Customer customer) {
        CustomerJpaEntity entity = new CustomerJpaEntity(customer.id(), customer.userId(), customer.fullName(),
                customer.email(), customer.phone(), customer.taxCode(), customer.segmentId(), customer.status());
        entity.applySalesOwner(customer.salesOwner().userId(), customer.salesOwner().state(),
                customer.salesOwner().since());
        return entity;
    }

    static AddressJpaEntity toNewEntity(java.util.UUID customerId, CustomerAddress address) {
        AddressJpaEntity entity = new AddressJpaEntity(address.id(), customerId, address.type(),
                address.recipientName(), address.phone(), address.line1(), address.line2(), address.wardCode(),
                address.wardName(), address.provinceCode(), address.provinceName(), address.countryCode(),
                address.postalCode(), address.defaultAddress());
        entity.applyGeo(address.geo());
        return entity;
    }

    static void apply(Customer customer, CustomerJpaEntity entity) {
        entity.apply(customer.fullName(), customer.phone(), customer.taxCode(), customer.segmentId(),
                customer.status());
        entity.applySalesOwner(customer.salesOwner().userId(), customer.salesOwner().state(),
                customer.salesOwner().since());
    }

    static void apply(CustomerAddress address, AddressJpaEntity entity) {
        entity.apply(address.type(), address.recipientName(), address.phone(), address.line1(),
                address.line2(), address.wardCode(), address.wardName(), address.provinceCode(),
                address.provinceName(), address.countryCode(), address.postalCode(),
                address.defaultAddress());
        entity.applyGeo(address.geo());
    }

    static CustomerSummary toSummary(CustomerJpaEntity entity) {
        return new CustomerSummary(entity.getId(), entity.getUserId(), entity.getFullName(),
                entity.getEmail(), entity.getPhone(), entity.getTaxCode(), entity.getSegmentId(),
                entity.getStatus().name(),
                entity.getVersion(), entity.getCreatedAt());
    }
}
