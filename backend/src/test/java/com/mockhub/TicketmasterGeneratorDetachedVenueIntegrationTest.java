package com.mockhub;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.mockhub.event.entity.Category;
import com.mockhub.event.entity.Event;
import com.mockhub.event.repository.CategoryRepository;
import com.mockhub.event.repository.EventRepository;
import com.mockhub.ticket.repository.TicketRepository;
import com.mockhub.ticketmaster.service.TicketmasterTicketGenerator;
import com.mockhub.venue.entity.Venue;
import com.mockhub.venue.repository.VenueRepository;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression test for #317. The Ticketmaster sync is not transactional, so it hands the
 * ticket generator entities that are already detached: a venue whose seat rows are
 * unloaded lazy collections, or an event whose venue is an uninitialized proxy. Mocked
 * unit tests never see a Hibernate proxy, so only a real persistence context catches it.
 * No test here is {@code @Transactional} — that would keep a session open and hide the bug.
 */
class TicketmasterGeneratorDetachedVenueIntegrationTest extends AbstractIntegrationTest {

    private static final int GENERIC_VENUE_SEATS = 500;

    @Autowired
    private TicketmasterTicketGenerator generator;
    @Autowired
    private VenueRepository venueRepository;
    @Autowired
    private EventRepository eventRepository;
    @Autowired
    private CategoryRepository categoryRepository;
    @Autowired
    private TicketRepository ticketRepository;

    private String tmVenueId;
    private Category category;

    @BeforeEach
    void seedVenueWithOneGeneratedEvent() {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        tmVenueId = "tm-venue-" + unique;

        Category newCategory = new Category();
        newCategory.setName("Sync Test " + unique);
        newCategory.setSlug("sync-test-" + unique);
        newCategory.setSortOrder(99);
        category = categoryRepository.save(newCategory);

        Venue venue = new Venue();
        venue.setName("Sync Arena " + unique);
        venue.setSlug("sync-arena-" + unique);
        venue.setAddressLine1("1 Test Way");
        venue.setCity("Las Vegas");
        venue.setState("NV");
        venue.setZipCode("89101");
        venue.setCountry("US");
        venue.setCapacity(0);
        venue.setVenueType("ARENA");
        venue.setTicketmasterVenueId(tmVenueId);
        Venue savedVenue = venueRepository.save(venue);

        // First event at a brand-new venue: this path always worked.
        Event first = eventRepository.save(newEvent("first-" + unique, savedVenue));
        generator.generateForEvent(first);
        assertThat(ticketCount(first)).isEqualTo(GENERIC_VENUE_SEATS);
    }

    @Test
    @DisplayName("a later event at an existing venue gets tickets (the sync's new-event path)")
    void generateForEvent_givenDetachedExistingVenue_createsTickets() {
        // Exactly what TicketmasterSyncService.resolveVenue returns: detached, seat rows unloaded.
        Venue detachedVenue = venueRepository.findByTicketmasterVenueId(tmVenueId).orElseThrow();
        Event second = eventRepository.save(newEvent("second-" + UUID.randomUUID(), detachedVenue));

        generator.generateForEvent(second);

        assertThat(ticketCount(second)).isEqualTo(GENERIC_VENUE_SEATS);
    }

    @Test
    @DisplayName("an empty existing event is repaired (the nightly self-heal path)")
    void repairMissingListingsForEvent_givenDetachedEvent_createsTickets() {
        Venue detachedVenue = venueRepository.findByTicketmasterVenueId(tmVenueId).orElseThrow();
        Long emptyEventId = eventRepository.save(
                newEvent("empty-" + UUID.randomUUID(), detachedVenue)).getId();
        // Reloaded the way the sync finds an existing event: its venue is a lazy proxy.
        Event detachedEvent = eventRepository.findById(emptyEventId).orElseThrow();

        generator.repairMissingListingsForEvent(detachedEvent);

        assertThat(ticketCount(detachedEvent)).isEqualTo(GENERIC_VENUE_SEATS);
    }

    private long ticketCount(Event event) {
        return ticketRepository.countByEventIdAndStatus(event.getId(), "AVAILABLE")
                + ticketRepository.countByEventIdAndStatus(event.getId(), "LISTED");
    }

    private Event newEvent(String slugSuffix, Venue venue) {
        Event event = new Event();
        event.setVenue(venue);
        event.setCategory(category);
        event.setName("Sync Test Event " + slugSuffix);
        event.setSlug("sync-test-event-" + slugSuffix);
        event.setEventDate(Instant.now().plus(30, ChronoUnit.DAYS));
        event.setStatus("ACTIVE");
        event.setBasePrice(new BigDecimal("50.00"));
        event.setTotalTickets(0);
        event.setAvailableTickets(0);
        return event;
    }
}
