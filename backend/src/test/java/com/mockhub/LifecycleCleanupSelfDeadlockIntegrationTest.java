package com.mockhub;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.mockhub.auth.entity.Role;
import com.mockhub.auth.entity.User;
import com.mockhub.auth.repository.RoleRepository;
import com.mockhub.auth.repository.UserRepository;
import com.mockhub.event.entity.Category;
import com.mockhub.event.entity.Event;
import com.mockhub.event.repository.CategoryRepository;
import com.mockhub.event.repository.EventRepository;
import com.mockhub.lifecycle.LifecycleCleanupService;
import com.mockhub.order.entity.Order;
import com.mockhub.order.entity.OrderItem;
import com.mockhub.order.entity.OrderStatus;
import com.mockhub.order.repository.OrderRepository;
import com.mockhub.ticket.entity.Listing;
import com.mockhub.ticket.entity.Ticket;
import com.mockhub.ticket.repository.ListingRepository;
import com.mockhub.ticket.repository.TicketRepository;
import com.mockhub.venue.entity.Section;
import com.mockhub.venue.entity.Venue;
import com.mockhub.venue.repository.VenueRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * An abandoned checkout on an event that has just passed: the cleanup run both expires the
 * listing and releases the checkout's ticket. In production (2026-12-20) the two steps took
 * the same ticket row on two connections and the scheduler thread waited on itself forever.
 *
 * <p>Not {@code @Transactional}: the bug needs committed rows and real row locks.
 */
class LifecycleCleanupSelfDeadlockIntegrationTest extends AbstractIntegrationTest {

    @Autowired private LifecycleCleanupService cleanupService;
    @Autowired private EventRepository eventRepository;
    @Autowired private VenueRepository venueRepository;
    @Autowired private CategoryRepository categoryRepository;
    @Autowired private TicketRepository ticketRepository;
    @Autowired private ListingRepository listingRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private RoleRepository roleRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("cleanup finishes when an abandoned checkout holds a ticket for an event that has passed")
    void runCleanup_givenAbandonedCheckoutOnPastEvent_completesAndReleasesTheSeat() throws Exception {
        long stamp = System.nanoTime();
        Venue venue = new Venue();
        venue.setName("Deadlock Venue " + stamp);
        venue.setSlug("deadlock-venue-" + stamp);
        venue.setCity("Hartford");
        venue.setState("CT");
        venue.setAddressLine1("1 Lock Way");
        venue.setZipCode("06103");
        venue.setCountry("US");
        venue.setCapacity(100);
        venue.setVenueType("ARENA");
        Section section = new Section();
        section.setVenue(venue);
        section.setName("GA");
        section.setSectionType("GENERAL_ADMISSION");
        section.setCapacity(100);
        section.setSortOrder(1);
        venue.getSections().add(section);
        venue = venueRepository.save(venue);
        section = venue.getSections().getFirst();

        Category category = categoryRepository.findAll().stream().findFirst().orElseGet(() -> {
            Category cat = new Category();
            cat.setName("Concerts");
            cat.setSlug("concerts");
            return categoryRepository.save(cat);
        });

        Event event = new Event();
        event.setName("deadlock-" + stamp);
        event.setSlug("deadlock-" + stamp);
        event.setDescription("Passed an hour ago");
        event.setVenue(venue);
        event.setCategory(category);
        event.setEventDate(Instant.now().minus(1, ChronoUnit.HOURS));
        event.setStatus("ACTIVE");
        event.setBasePrice(new BigDecimal("50.00"));
        event.setMinPrice(new BigDecimal("40.00"));
        event.setMaxPrice(new BigDecimal("100.00"));
        event.setTotalTickets(100);
        event.setAvailableTickets(100);
        event = eventRepository.save(event);

        Ticket ticket = new Ticket();
        ticket.setEvent(event);
        ticket.setSection(section);
        ticket.setTicketType("GENERAL_ADMISSION");
        ticket.setFaceValue(new BigDecimal("50.00"));
        ticket.setStatus("RESERVED");
        ticket.setBarcode("DEADLOCK-" + stamp);
        ticket = ticketRepository.save(ticket);

        Listing listing = new Listing();
        listing.setTicket(ticket);
        listing.setEvent(event);
        listing.setListedPrice(new BigDecimal("75.00"));
        listing.setComputedPrice(new BigDecimal("75.00"));
        listing.setPriceMultiplier(BigDecimal.ONE);
        listing.setStatus("ACTIVE");
        listing.setListedAt(Instant.now());
        listing = listingRepository.save(listing);

        Role role = roleRepository.findByName("ROLE_BUYER")
                .orElseGet(() -> roleRepository.save(new Role("ROLE_BUYER")));
        User user = new User();
        user.setEmail("deadlock-" + stamp + "@test.com");
        user.setFirstName("Dead");
        user.setLastName("Lock");
        user.setPasswordHash(passwordEncoder.encode("test-password"));
        user.setRoles(Set.of(role));
        user = userRepository.save(user);

        Order order = new Order();
        order.setUser(user);
        order.setOrderNumber("MH-LOCK-" + (stamp % 100000000L));
        order.setStatus(OrderStatus.PENDING);
        order.setSubtotal(new BigDecimal("75.00"));
        order.setServiceFee(new BigDecimal("7.50"));
        order.setTotal(new BigDecimal("82.50"));
        order.setPaymentMethod("mock");
        OrderItem item = new OrderItem();
        item.setOrder(order);
        item.setListing(listing);
        item.setTicket(ticket);
        item.setPricePaid(new BigDecimal("75.00"));
        order.getItems().add(item);
        order = orderRepository.save(order);
        // created_at is not updatable through JPA; the sweep only takes checkouts older than its cutoff.
        jdbcTemplate.update("UPDATE orders SET created_at = now() - interval '2 hours' WHERE id = ?",
                order.getId());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> run = executor.submit(cleanupService::runCleanup);
        try {
            run.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            // Free the stuck connections so the rest of the suite is not starved of them.
            Integer waiting = jdbcTemplate.queryForObject(
                    "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity "
                            + "WHERE wait_event_type = 'Lock' AND pid <> pg_backend_pid()", Integer.class);
            fail("runCleanup did not finish in 30s; " + waiting + " connection(s) were waiting on a row lock");
        } finally {
            executor.shutdownNow();
        }

        assertEquals(OrderStatus.FAILED, orderRepository.findById(order.getId()).orElseThrow().getStatus());
        assertEquals("AVAILABLE", ticketRepository.findById(ticket.getId()).orElseThrow().getStatus());
        assertEquals("EXPIRED", listingRepository.findById(listing.getId()).orElseThrow().getStatus());
    }
}
