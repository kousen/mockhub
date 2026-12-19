package com.mockhub.ticketmaster.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.security.SecureRandom;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.mockhub.auth.entity.User;
import com.mockhub.auth.repository.UserRepository;
import com.mockhub.event.entity.Event;
import com.mockhub.ticket.entity.Listing;
import com.mockhub.ticket.entity.Ticket;
import com.mockhub.ticket.repository.ListingRepository;
import com.mockhub.ticket.repository.TicketRepository;
import com.mockhub.venue.entity.Seat;
import com.mockhub.venue.entity.SeatRow;
import com.mockhub.venue.entity.Section;
import com.mockhub.venue.entity.Venue;
import com.mockhub.venue.repository.VenueRepository;

@Component
public class TicketmasterTicketGenerator {

    private static final Logger log = LoggerFactory.getLogger(TicketmasterTicketGenerator.class);
    private static final double LISTING_PERCENTAGE = 0.35;
    private static final int SEATS_PER_ROW = 20;
    private static final String TICKET_TYPE_STANDARD = "STANDARD";
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_AVAILABLE = "AVAILABLE";
    private static final String STATUS_LISTED = "LISTED";
    private static final String STATUS_RESERVED = "RESERVED";
    private static final String STATUS_SOLD = "SOLD";

    private final TicketRepository ticketRepository;
    private final ListingRepository listingRepository;
    private final UserRepository userRepository;
    private final VenueRepository venueRepository;
    private final SecureRandom random = new SecureRandom();

    public TicketmasterTicketGenerator(TicketRepository ticketRepository,
                                       ListingRepository listingRepository,
                                       UserRepository userRepository,
                                       VenueRepository venueRepository) {
        this.ticketRepository = ticketRepository;
        this.listingRepository = listingRepository;
        this.userRepository = userRepository;
        this.venueRepository = venueRepository;
    }

    @Transactional
    public void generateForEvent(Event event) {
        Venue venue = managedVenue(event.getVenue());

        // If venue has no sections, create generic ones and flush to DB
        if (venue.getSections().isEmpty()) {
            createGenericSections(venue);
            Venue savedVenue = venueRepository.saveAndFlush(venue);
            event.setVenue(savedVenue);
            venue = savedVenue;
        }

        List<User> sellers = userRepository.findAll().stream()
                .filter(u -> !u.getEmail().equals("admin@mockhub.com"))
                .toList();

        if (sellers.isEmpty()) {
            log.warn("No sellers available for ticket generation, skipping listings for event: {}",
                    event.getName());
            createTicketsOnly(event, venue);
            return;
        }

        int totalTickets = 0;
        int totalListings = 0;
        int sellerIndex = 0;

        for (Section section : venue.getSections()) {
            List<Ticket> sectionTickets = new ArrayList<>();

            for (SeatRow row : section.getSeatRows()) {
                for (Seat seat : row.getSeats()) {
                    Ticket ticket = new Ticket();
                    ticket.setEvent(event);
                    ticket.setSeat(seat);
                    ticket.setSection(section);
                    ticket.setTicketType(TICKET_TYPE_STANDARD);
                    ticket.setFaceValue(event.getBasePrice());
                    ticket.setStatus(STATUS_AVAILABLE);
                    ticket.setBarcode(UUID.randomUUID().toString().substring(0, 12));
                    sectionTickets.add(ticket);
                }
            }

            List<Ticket> savedTickets = ticketRepository.saveAll(sectionTickets);
            totalTickets += savedTickets.size();

            List<Listing> sectionListings = new ArrayList<>();
            for (Ticket ticket : savedTickets) {
                if (random.nextDouble() < LISTING_PERCENTAGE) {
                    Listing listing = new Listing();
                    listing.setTicket(ticket);
                    listing.setEvent(event);

                    double priceVariation = 0.80 + (random.nextDouble() * 0.40);
                    BigDecimal listedPrice = event.getBasePrice()
                            .multiply(BigDecimal.valueOf(priceVariation))
                            .setScale(2, RoundingMode.HALF_UP);
                    listing.setListedPrice(listedPrice);
                    listing.setComputedPrice(listedPrice);
                    listing.setPriceMultiplier(BigDecimal.valueOf(priceVariation)
                            .setScale(3, RoundingMode.HALF_UP));
                    listing.setStatus(STATUS_ACTIVE);
                    listing.setListedAt(Instant.now());
                    listing.setSeller(sellers.get(sellerIndex % sellers.size()));
                    sellerIndex++;

                    sectionListings.add(listing);
                    ticket.setStatus(STATUS_LISTED);
                }
            }

            if (!sectionListings.isEmpty()) {
                listingRepository.saveAll(sectionListings);
                ticketRepository.saveAll(savedTickets.stream()
                        .filter(t -> STATUS_LISTED.equals(t.getStatus()))
                        .toList());
                totalListings += sectionListings.size();
            }
        }

        log.info("Generated {} tickets and {} listings for event: {}",
                totalTickets, totalListings, event.getName());
    }

    /**
     * The Ticketmaster sync is not transactional, so the venue it hands over is detached:
     * its sections or seat rows are unloaded lazy collections, or the venue itself is an
     * uninitialized proxy. Reload it inside this method's transaction so they can load (#317).
     * A venue without an id has never been saved, so there is nothing to reload; the sync
     * always saves first, and only unit tests with hand-built venues take that branch.
     */
    private Venue managedVenue(Venue venue) {
        Long venueId = venue.getId();
        if (venueId == null) {
            return venue;
        }
        return venueRepository.findById(venueId).orElseThrow(() ->
                new IllegalStateException("Venue " + venueId + " not found while generating tickets"));
    }

    @Transactional
    public boolean repairMissingListingsForEvent(Event event) {
        long activeListings = listingRepository.countByEventIdAndStatus(event.getId(), STATUS_ACTIVE);
        if (activeListings > 0) {
            return false;
        }

        long existingTickets = ticketRepository.countByEventIdAndStatus(event.getId(), STATUS_AVAILABLE)
                + ticketRepository.countByEventIdAndStatus(event.getId(), STATUS_LISTED)
                + ticketRepository.countByEventIdAndStatus(event.getId(), STATUS_SOLD)
                + ticketRepository.countByEventIdAndStatus(event.getId(), STATUS_RESERVED);
        if (existingTickets == 0) {
            generateForEvent(event);
            return listingRepository.countByEventIdAndStatus(event.getId(), STATUS_ACTIVE) > 0;
        }

        List<Ticket> availableTickets = ticketRepository.findByEventIdAndStatus(event.getId(), STATUS_AVAILABLE);
        if (availableTickets.isEmpty()) {
            log.warn("Event '{}' has tickets but no AVAILABLE tickets to list", event.getName());
            return false;
        }

        List<User> sellers = findSellers();
        if (sellers.isEmpty()) {
            log.warn("No sellers available to repair listings for event: {}", event.getName());
            return false;
        }

        List<Listing> listings = new ArrayList<>();
        int sellerIndex = 0;
        for (Ticket ticket : availableTickets) {
            if (random.nextDouble() < LISTING_PERCENTAGE) {
                listings.add(createListing(event, ticket, sellers.get(sellerIndex % sellers.size())));
                ticket.setStatus(STATUS_LISTED);
                sellerIndex++;
            }
        }

        if (listings.isEmpty()) {
            Listing listing = createListing(event, availableTickets.getFirst(), sellers.getFirst());
            listings.add(listing);
            availableTickets.getFirst().setStatus(STATUS_LISTED);
        }

        listingRepository.saveAll(listings);
        ticketRepository.saveAll(availableTickets.stream()
                .filter(t -> STATUS_LISTED.equals(t.getStatus()))
                .toList());
        log.info("Repaired {} missing listings for event: {}", listings.size(), event.getName());
        return true;
    }

    void createGenericSections(Venue venue) {
        record SectionTemplate(String name, String type, String color, int rowCount,
                               double capacityFraction) {
        }

        List<SectionTemplate> templates = List.of(
                new SectionTemplate("Floor", "FLOOR", "#FF4444", 5, 0.20),
                new SectionTemplate("Lower Level", "LOWER", "#4488FF", 10, 0.40),
                new SectionTemplate("Upper Level", "UPPER", "#44BB44", 10, 0.40));

        int totalCapacity = 0;
        int sortOrder = 0;

        for (SectionTemplate template : templates) {
            Section section = new Section();
            section.setVenue(venue);
            section.setName(template.name());
            section.setSectionType(template.type());
            section.setSortOrder(sortOrder++);
            section.setColorHex(template.color());
            section.setSvgPathId(template.name().toLowerCase().replace(" ", "-"));

            int sectionCapacity = template.rowCount() * SEATS_PER_ROW;
            section.setCapacity(sectionCapacity);
            totalCapacity += sectionCapacity;

            List<SeatRow> rows = new ArrayList<>();
            for (int r = 0; r < template.rowCount(); r++) {
                SeatRow row = new SeatRow();
                row.setSection(section);
                row.setRowLabel(String.valueOf((char) ('A' + r)));
                row.setSeatCount(SEATS_PER_ROW);
                row.setSortOrder(r);

                List<Seat> seats = new ArrayList<>();
                for (int s = 1; s <= SEATS_PER_ROW; s++) {
                    Seat seat = new Seat();
                    seat.setRow(row);
                    seat.setSeatNumber(String.valueOf(s));
                    seat.setSeatType(TICKET_TYPE_STANDARD);
                    seat.setAisle(s == 1 || s == SEATS_PER_ROW);
                    seats.add(seat);
                }
                row.setSeats(seats);
                rows.add(row);
            }
            section.setSeatRows(rows);
            venue.getSections().add(section);
        }

        venue.setCapacity(totalCapacity);
        log.info("Created generic sections for venue: {} (capacity: {})",
                venue.getName(), totalCapacity);
    }

    private void createTicketsOnly(Event event, Venue venue) {
        int totalTickets = 0;
        for (Section section : venue.getSections()) {
            List<Ticket> sectionTickets = new ArrayList<>();
            for (SeatRow row : section.getSeatRows()) {
                for (Seat seat : row.getSeats()) {
                    Ticket ticket = new Ticket();
                    ticket.setEvent(event);
                    ticket.setSeat(seat);
                    ticket.setSection(section);
                    ticket.setTicketType(TICKET_TYPE_STANDARD);
                    ticket.setFaceValue(event.getBasePrice());
                    ticket.setStatus(STATUS_AVAILABLE);
                    ticket.setBarcode(UUID.randomUUID().toString().substring(0, 12));
                    sectionTickets.add(ticket);
                }
            }
            ticketRepository.saveAll(sectionTickets);
            totalTickets += sectionTickets.size();
        }
        log.info("Generated {} tickets (no listings) for event: {}", totalTickets, event.getName());
    }

    private List<User> findSellers() {
        return userRepository.findAll().stream()
                .filter(u -> !u.getEmail().equals("admin@mockhub.com"))
                .toList();
    }

    private Listing createListing(Event event, Ticket ticket, User seller) {
        Listing listing = new Listing();
        listing.setTicket(ticket);
        listing.setEvent(event);

        double priceVariation = 0.80 + (random.nextDouble() * 0.40);
        BigDecimal listedPrice = event.getBasePrice()
                .multiply(BigDecimal.valueOf(priceVariation))
                .setScale(2, RoundingMode.HALF_UP);
        listing.setListedPrice(listedPrice);
        listing.setComputedPrice(listedPrice);
        listing.setPriceMultiplier(BigDecimal.valueOf(priceVariation)
                .setScale(3, RoundingMode.HALF_UP));
        listing.setStatus(STATUS_ACTIVE);
        listing.setListedAt(Instant.now());
        listing.setSeller(seller);
        return listing;
    }
}
