package com.flashticket.payment_service.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinColumns;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "tbl_payment_confirmations", schema = "payment_schema")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentConfirmation implements Persistable<UUID> {

  // ID được gán trước save; cờ này giúp Spring Data chọn persist cho entity mới.
  @Transient
  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  private boolean newEntity = true;

  @Override
  public boolean isNew() {
    return newEntity;
  }

  @PostLoad
  @PostPersist
  void markNotNew() {
    newEntity = false;
  }

  @Override
  public UUID getId() {
    return orderId;
  }

  public static PaymentConfirmation accepted(Charge charge, Instant confirmedAt) {
    var confirmation = new PaymentConfirmation();
    confirmation.orderId = charge.getOrderId();
    confirmation.chargeId = charge.getId();
    confirmation.amount = charge.getAmount();
    confirmation.currency = charge.getCurrency();
    confirmation.confirmedAt = confirmedAt;
    return confirmation;
  }

  @Id
  @Column(name = "order_id", nullable = false)
  private UUID orderId;

  @Column(name = "charge_id", nullable = false)
  private UUID chargeId;

  @Column(
      name = "amount",
      nullable = false,
      precision = 19,
      scale = 0,
      columnDefinition = "money_amount")
  private BigDecimal amount;

  @Column(name = "currency", nullable = false, columnDefinition = "currency_code")
  private String currency;

  @Column(name = "confirmed_at", nullable = false)
  private Instant confirmedAt;

  @Setter(AccessLevel.NONE)
  @OneToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumns({
    @JoinColumn(
        name = "order_id",
        referencedColumnName = "order_id",
        insertable = false,
        updatable = false),
    @JoinColumn(
        name = "amount",
        referencedColumnName = "expected_amount",
        insertable = false,
        updatable = false),
    @JoinColumn(
        name = "currency",
        referencedColumnName = "currency",
        insertable = false,
        updatable = false)
  })
  private OrderPaymentSnapshot orderSnapshot;

  @Setter(AccessLevel.NONE)
  @OneToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumns({
    @JoinColumn(
        name = "charge_id",
        referencedColumnName = "id",
        insertable = false,
        updatable = false),
    @JoinColumn(
        name = "order_id",
        referencedColumnName = "order_id",
        insertable = false,
        updatable = false),
    @JoinColumn(
        name = "amount",
        referencedColumnName = "amount",
        insertable = false,
        updatable = false),
    @JoinColumn(
        name = "currency",
        referencedColumnName = "currency",
        insertable = false,
        updatable = false)
  })
  private Charge charge;

  @Setter(AccessLevel.NONE)
  @OneToMany(mappedBy = "confirmation", fetch = FetchType.LAZY)
  private List<EventRefundItem> refundItems = new ArrayList<>();
}
