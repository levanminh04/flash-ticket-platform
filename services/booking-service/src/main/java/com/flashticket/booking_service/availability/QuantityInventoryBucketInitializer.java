package com.flashticket.booking_service.availability;

import com.flashticket.booking_service.availability.repository.TicketTypeInventoryRepository;
import com.flashticket.booking_service.availability.service.QuantityInventoryBucketService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

@Component
@Profile("!postgres-read-only")
@RequiredArgsConstructor
public class QuantityInventoryBucketInitializer implements SmartInitializingSingleton {
  private final TicketTypeInventoryRepository ticketTypeInventoryRepository;
  private final QuantityInventoryBucketService bucketService;

  @Override
  public void afterSingletonsInstantiated() {
    while (true) {
      var eventIds = ticketTypeInventoryRepository.findUnbucketedEventIds(PageRequest.of(0, 100));
      if (eventIds.isEmpty()) break;
      eventIds.forEach(bucketService::initializeEvent);
    }
  }
}
