package com.flashticket.event_service.persistence;

import com.flashticket.event_service.api.EventViews;
import com.flashticket.event_service.api.SeatMap;
import com.flashticket.event_service.domain.DraftConfiguration;
import com.flashticket.event_service.domain.EventData;
import com.flashticket.event_service.web.EventProblem;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class EventRepository {
  private final NamedParameterJdbcTemplate jdbc;
  private final SeatMapRepository maps;

  @org.springframework.beans.factory.annotation.Value("${event.public.hide-test-events:false}")
  private boolean hideTestEvents;

  public boolean hiddenFromPublic(String title) {
    if (!hideTestEvents || title == null) return false;
    String normalized = title.stripLeading().toLowerCase(Locale.ROOT);
    return normalized.startsWith("[test]")
        || normalized.startsWith("[k6 test")
        || normalized.startsWith("test ")
        || normalized.startsWith("k6-");
  }

  private String publicVisibilitySql() {
    return hideTestEvents
        ? " AND lower(ltrim(e.title)) NOT LIKE '[test]%' "
            + "AND lower(ltrim(e.title)) NOT LIKE '[k6 test%' "
            + "AND lower(ltrim(e.title)) NOT LIKE 'test %' "
            + "AND lower(ltrim(e.title)) NOT LIKE 'k6-%' "
        : " ";
  }

  public EventRepository(org.springframework.jdbc.core.JdbcTemplate jdbc, SeatMapRepository maps) {
    this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    this.maps = maps;
  }

  private static final ZoneId VIETNAM_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

  private static final String SELECT =
      "SELECT e.*,v.name AS venue_name FROM event_schema.tbl_events e LEFT JOIN"
          + " event_schema.tbl_venues v ON v.id=e.venue_id ";

  public Optional<EventData> find(UUID id, boolean lock) {
    var rows =
        jdbc.query(
            SELECT + "WHERE e.id=:id" + (lock ? " FOR UPDATE OF e" : ""),
            Map.of("id", id),
            (rs, n) -> row(rs));
    return rows.stream().findFirst().map(this::children);
  }

  public List<EventData> list(
      String owner,
      String status,
      String query,
      UUID category,
      Instant before,
      UUID beforeId,
      int size,
      boolean published) {
    return list(
        owner, status, query, category, null, null, null, null, true, before, beforeId, size,
        published);
  }

  public List<EventData> list(
      String owner,
      String status,
      String query,
      UUID category,
      LocalDate fromDate,
      LocalDate toDate,
      BigDecimal maxPrice,
      String venue,
      boolean includePast,
      Instant before,
      UUID beforeId,
      int size,
      boolean published) {
    var sql = new StringBuilder(SELECT + "WHERE e.sales_mode IN ('QUANTITY','SEAT_MAP')");
    var params = new MapSqlParameterSource();
    if (owner != null) {
      sql.append(" AND e.organizer_subject=:owner");
      params.addValue("owner", owner);
    }
    if (published) sql.append(" AND e.status='PUBLISHED'").append(publicVisibilitySql());
    else if (status != null) {
      sql.append(" AND e.status=:status");
      params.addValue("status", status);
    }
    if (published && !includePast && fromDate == null && toDate == null) {
      sql.append(" AND COALESCE(e.ends_at,e.starts_at)>=:now");
      params.addValue("now", utc(Instant.now()));
    }
    if (query != null && !query.isBlank()) {
      sql.append(
          " AND (e.title ILIKE :query ESCAPE '!' OR e.short_description ILIKE :query ESCAPE '!')");
      params.addValue(
          "query",
          "%" + query.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
    }
    if (category != null) {
      sql.append(" AND e.category_id=:category");
      params.addValue("category", category);
    }
    if (fromDate != null) {
      sql.append(" AND e.starts_at>=:fromStart");
      params.addValue("fromStart", utc(fromDate.atStartOfDay(VIETNAM_ZONE).toInstant()));
    }
    if (toDate != null) {
      sql.append(" AND e.starts_at<:toEnd");
      params.addValue("toEnd", utc(toDate.plusDays(1).atStartOfDay(VIETNAM_ZONE).toInstant()));
    }
    if (maxPrice != null) {
      sql.append(
          " AND EXISTS (SELECT 1 FROM event_schema.tbl_ticket_types tt WHERE tt.event_id=e.id AND"
              + " tt.unit_price<=:maxPrice)");
      params.addValue("maxPrice", maxPrice);
    }
    if (venue != null && !venue.isBlank()) {
      sql.append(" AND LOWER(v.name)=LOWER(:venue)");
      params.addValue("venue", venue.trim());
    }
    if (before != null) {
      if (published) {
        sql.append(" AND (e.starts_at,e.id)>(:before,:beforeId)");
      } else {
        sql.append(" AND (e.created_at,e.id)<(:before,:beforeId)");
      }
      params.addValue("before", utc(before));
      params.addValue("beforeId", beforeId);
    }
    sql.append(
        published
            ? " ORDER BY e.starts_at ASC,e.id ASC LIMIT :limit"
            : " ORDER BY e.created_at DESC,e.id DESC LIMIT :limit");
    params.addValue("limit", size);
    return jdbc.query(sql.toString(), params, (rs, n) -> row(rs));
  }

  public List<EventData> withChildren(List<EventData> events) {
    return withChildren(events, true);
  }

  public List<EventData> withChildren(List<EventData> events, boolean includeSeatMap) {
    if (events.isEmpty()) return List.of();
    var ids = events.stream().map(EventData::id).toList();
    var params = Map.of("ids", ids);
    Map<UUID, List<EventData.Image>> images = new HashMap<>();
    Map<UUID, List<EventData.TicketType>> types = new HashMap<>();
    Map<UUID, List<EventData.Promotion>> promotions = new HashMap<>();
    jdbc.query(
        "SELECT * FROM event_schema.tbl_event_images WHERE event_id IN (:ids) ORDER BY"
            + " image_role,display_order,id",
        params,
        (org.springframework.jdbc.core.RowCallbackHandler)
            rs ->
                images
                    .computeIfAbsent(rs.getObject("event_id", UUID.class), k -> new ArrayList<>())
                    .add(image(rs)));
    jdbc.query(
        "SELECT * FROM event_schema.tbl_ticket_types WHERE event_id IN (:ids) ORDER BY id",
        params,
        (org.springframework.jdbc.core.RowCallbackHandler)
            rs ->
                types
                    .computeIfAbsent(rs.getObject("event_id", UUID.class), k -> new ArrayList<>())
                    .add(type(rs)));
    jdbc.query(
        "SELECT * FROM event_schema.tbl_promotions WHERE event_id IN (:ids) ORDER BY id",
        params,
        (org.springframework.jdbc.core.RowCallbackHandler)
            rs ->
                promotions
                    .computeIfAbsent(rs.getObject("event_id", UUID.class), k -> new ArrayList<>())
                    .add(promotion(rs)));
    Map<UUID, SeatMap> layouts = includeSeatMap ? maps.load(ids) : Map.of();
    return events.stream()
        .map(
            e ->
                copy(
                    e,
                    images.getOrDefault(e.id(), List.of()),
                    types.getOrDefault(e.id(), List.of()),
                    promotions.getOrDefault(e.id(), List.of()),
                    layouts.get(e.id())))
        .toList();
  }

  private EventData children(EventData event) {
    return withChildren(List.of(event)).getFirst();
  }

  public void references(DraftConfiguration draft) {
    if (draft.categoryId() != null
        && !Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM event_schema.tbl_categories WHERE id=:id)",
                Map.of("id", draft.categoryId()),
                Boolean.class))) throw EventProblem.invalid("categoryId");
    if (draft.venueId() != null && !venueExists(draft.venueId()))
      throw EventProblem.invalid("venueId");
  }

  public boolean venueExists(UUID id) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM event_schema.tbl_venues WHERE id=:id)",
            Map.of("id", id),
            Boolean.class));
  }

  public void insert(UUID id, String organizer, DraftConfiguration draft) {
    var p = parameters(id, draft).addValue("organizer", organizer);
    jdbc.update(
        "INSERT INTO"
            + " event_schema.tbl_events(id,organizer_subject,category_id,venue_id,title,short_description,description,sales_mode,status,starts_at,ends_at,sale_starts_at,sale_ends_at,checkin_starts_at,checkin_ends_at,purchase_limit)"
            + " VALUES(:id,:organizer,:category,:venue,:title,:shortDescription,:description,:mode,'DRAFT',:start,:end,:saleStart,:saleEnd,:start,:end,:limit)",
        p);
    replaceChildren(id, draft);
  }

  public void update(EventData existing, DraftConfiguration draft) {
    var p = parameters(existing.id(), draft).addValue("version", existing.rowVersion());
    int changed =
        jdbc.update(
            "UPDATE event_schema.tbl_events SET"
                + " category_id=:category,venue_id=:venue,title=:title,short_description=:shortDescription,description=:description,starts_at=:start,ends_at=:end,sale_starts_at=:saleStart,sale_ends_at=:saleEnd,checkin_starts_at=:start,checkin_ends_at=:end,purchase_limit=:limit,row_version=row_version+1,source_config_version=source_config_version+1,updated_at=clock_timestamp()"
                + " WHERE id=:id AND row_version=:version AND status='DRAFT'",
            p);
    if (changed != 1) throw EventProblem.conflict("STALE_EVENT_VERSION");
    replaceChildren(existing.id(), draft);
  }

  public void transition(EventData existing, String next, BigDecimal fee, String actor) {
    var p =
        new MapSqlParameterSource("id", existing.id())
            .addValue("version", existing.rowVersion())
            .addValue("next", next)
            .addValue("fee", fee)
            .addValue("actor", actor);
    String review =
        "APPROVED".equals(next)
            ? ",fee_rate=:fee,approved_by=:actor,approved_at=clock_timestamp()"
            : "";
    if ("DRAFT".equals(next)) review = ",fee_rate=NULL,approved_by=NULL,approved_at=NULL";
    int count =
        jdbc.update(
            "UPDATE event_schema.tbl_events SET"
                + " status=:next,row_version=row_version+1,source_config_version=source_config_version+1,updated_at=clock_timestamp()"
                + review
                + " WHERE id=:id AND row_version=:version",
            p);
    if (count != 1) throw EventProblem.conflict("STALE_EVENT_VERSION");
  }

  public void replaceImages(EventData existing, List<EventData.Image> images) {
    int changed =
        jdbc.update(
            "UPDATE event_schema.tbl_events SET"
                + " row_version=row_version+1,source_config_version=source_config_version+1,updated_at=clock_timestamp()"
                + " WHERE id=:id AND row_version=:version AND status='DRAFT'",
            new MapSqlParameterSource("id", existing.id())
                .addValue("version", existing.rowVersion()));
    if (changed != 1) throw EventProblem.conflict("STALE_EVENT_VERSION");
    jdbc.update(
        "DELETE FROM event_schema.tbl_event_images WHERE event_id=:id",
        Map.of("id", existing.id()));
    for (var image : images)
      jdbc.update(
          "INSERT INTO"
              + " event_schema.tbl_event_images(id,event_id,object_reference,display_order,image_role)"
              + " VALUES(:id,:event,:reference,:position,:role)",
          new MapSqlParameterSource("id", image.id())
              .addValue("event", existing.id())
              .addValue("reference", image.objectReference())
              .addValue("position", image.displayOrder())
              .addValue("role", image.role().name()));
  }

  public boolean imageReferenced(String reference) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM event_schema.tbl_event_images WHERE"
                + " object_reference=:reference) OR EXISTS(SELECT 1 FROM"
                + " event_schema.tbl_event_layouts WHERE background_image_reference=:reference)",
            Map.of("reference", reference),
            Boolean.class));
  }

  public List<EventViews.Lookup> categories() {
    return jdbc.query(
        "SELECT id,name FROM event_schema.tbl_categories ORDER BY name,id",
        Map.of(),
        (rs, n) ->
            new EventViews.Lookup(rs.getObject("id", UUID.class), rs.getString("name"), null));
  }

  private static final String VENUE_COLUMNS =
      "id,name,address,description,image_url,google_maps_url";

  public List<EventViews.Venue> venues() {
    return jdbc.query(
        "SELECT " + VENUE_COLUMNS + " FROM event_schema.tbl_venues ORDER BY name,id",
        Map.of(),
        EventRepository::mapVenue);
  }

  public EventViews.HomeDiscovery homeDiscovery() {
    var now = utc(Instant.now());
    var liveWhere =
        "FROM event_schema.tbl_events e WHERE e.sales_mode IN ('QUANTITY','SEAT_MAP') AND"
            + " e.status='PUBLISHED' "
            + publicVisibilitySql()
            + " AND COALESCE(e.ends_at,e.starts_at)>=:now";
    var nowParam = Map.of("now", now);

    Long totalCount = jdbc.queryForObject("SELECT COUNT(*) " + liveWhere, nowParam, Long.class);
    long totalLiveEvents = totalCount == null ? 0L : totalCount;

    var rowSelect =
        "SELECT e.id,e.organizer_subject,e.title,e.category_id,e.starts_at,e.ends_at,v.name AS"
            + " venue_name FROM event_schema.tbl_events e LEFT JOIN event_schema.tbl_venues v ON"
            + " v.id=e.venue_id WHERE e.sales_mode IN ('QUANTITY','SEAT_MAP') AND"
            + " e.status='PUBLISHED' "
            + publicVisibilitySql()
            + " AND COALESCE(e.ends_at,e.starts_at)>=:now ";

    List<HomeEventRow> upcomingRows =
        jdbc.query(
            rowSelect + "ORDER BY e.starts_at ASC,e.id ASC LIMIT 4",
            nowParam,
            EventRepository::mapHomeRow);

    List<HomeEventRow> featuredRows =
        jdbc.query(
            rowSelect
                + "ORDER BY EXISTS (SELECT 1 FROM event_schema.tbl_event_images i WHERE"
                + " i.event_id=e.id AND i.image_role='BANNER') DESC, e.starts_at ASC, e.id ASC"
                + " LIMIT 4",
            nowParam,
            EventRepository::mapHomeRow);

    record CatAgg(UUID id, String name, long count) {}
    List<CatAgg> topCats =
        jdbc.query(
            "SELECT c.id, c.name, COUNT(e.id) AS cnt "
                + "FROM event_schema.tbl_events e "
                + "JOIN event_schema.tbl_categories c ON c.id=e.category_id "
                + "WHERE e.sales_mode IN ('QUANTITY','SEAT_MAP') AND e.status='PUBLISHED' "
                + publicVisibilitySql()
                + " AND COALESCE(e.ends_at,e.starts_at)>=:now "
                + "GROUP BY c.id, c.name ORDER BY cnt DESC, c.name ASC LIMIT 4",
            nowParam,
            (rs, n) ->
                new CatAgg(
                    rs.getObject("id", UUID.class), rs.getString("name"), rs.getLong("cnt")));

    Map<UUID, List<HomeEventRow>> rowsByCategory = new HashMap<>();
    if (!topCats.isEmpty()) {
      var catParams =
          new MapSqlParameterSource("now", now)
              .addValue("catIds", topCats.stream().map(CatAgg::id).toList());
      jdbc.query(
          "SELECT id,organizer_subject,title,category_id,starts_at,ends_at,venue_name FROM (SELECT"
              + " e.id,e.organizer_subject,e.title,e.category_id,e.starts_at,e.ends_at,v.name AS"
              + " venue_name,ROW_NUMBER() OVER (PARTITION BY e.category_id ORDER BY e.starts_at"
              + " ASC,e.id ASC) AS rn FROM event_schema.tbl_events e LEFT JOIN"
              + " event_schema.tbl_venues v ON v.id=e.venue_id WHERE e.sales_mode IN"
              + " ('QUANTITY','SEAT_MAP') AND e.status='PUBLISHED' "
              + publicVisibilitySql()
              + " "
              + "AND COALESCE(e.ends_at,e.starts_at)>=:now AND e.category_id IN (:catIds)"
              + ") ranked WHERE rn <= 5 ORDER BY starts_at ASC, id ASC",
          catParams,
          (org.springframework.jdbc.core.RowCallbackHandler)
              rs -> {
                var item = mapHomeRow(rs, 0);
                rowsByCategory.computeIfAbsent(item.categoryId(), k -> new ArrayList<>()).add(item);
              });
    }

    List<EventViews.HomeOrganizerCount> topOrganizers =
        jdbc.query(
            "SELECT e.organizer_subject, COUNT(*) AS cnt FROM event_schema.tbl_events e "
                + "WHERE e.sales_mode IN ('QUANTITY','SEAT_MAP') AND e.status='PUBLISHED' "
                + publicVisibilitySql()
                + " AND e.organizer_subject IS NOT NULL GROUP BY e.organizer_subject ORDER BY cnt"
                + " DESC, e.organizer_subject ASC LIMIT 10",
            Map.of(),
            (rs, n) ->
                new EventViews.HomeOrganizerCount(
                    rs.getString("organizer_subject"), rs.getLong("cnt")));

    Set<UUID> eventIds = new LinkedHashSet<>();
    upcomingRows.forEach(r -> eventIds.add(r.id()));
    featuredRows.forEach(r -> eventIds.add(r.id()));
    rowsByCategory.values().forEach(list -> list.forEach(r -> eventIds.add(r.id())));

    Map<UUID, String> banners = new HashMap<>();
    Map<UUID, BigDecimal> minPrices = new HashMap<>();
    if (!eventIds.isEmpty()) {
      var idParams = Map.of("ids", List.copyOf(eventIds));
      jdbc.query(
          "SELECT event_id, object_reference FROM (SELECT event_id, object_reference, ROW_NUMBER()"
              + " OVER (PARTITION BY event_id ORDER BY display_order ASC, id ASC) AS rn FROM"
              + " event_schema.tbl_event_images WHERE event_id IN (:ids) AND image_role='BANNER') b"
              + " WHERE rn = 1",
          idParams,
          (org.springframework.jdbc.core.RowCallbackHandler)
              rs ->
                  banners.put(
                      rs.getObject("event_id", UUID.class), rs.getString("object_reference")));
      jdbc.query(
          "SELECT event_id, MIN(unit_price) AS min_price FROM event_schema.tbl_ticket_types WHERE"
              + " event_id IN (:ids) GROUP BY event_id",
          idParams,
          (org.springframework.jdbc.core.RowCallbackHandler)
              rs ->
                  minPrices.put(
                      rs.getObject("event_id", UUID.class), rs.getBigDecimal("min_price")));
    }

    Function<HomeEventRow, EventViews.HomeCard> toCard =
        r -> {
          BigDecimal min = minPrices.get(r.id());
          return new EventViews.HomeCard(
              r.id(),
              r.organizerSubject(),
              r.title(),
              r.categoryId(),
              r.startsAt(),
              r.endsAt(),
              r.venueName(),
              banners.get(r.id()),
              min == null ? null : min.toPlainString(),
              min == null ? null : "VND");
        };

    var featured = featuredRows.stream().map(toCard).toList();
    var upcoming = upcomingRows.stream().map(toCard).toList();
    var categories =
        topCats.stream()
            .map(
                c ->
                    new EventViews.HomeCategorySection(
                        c.id(),
                        c.name(),
                        c.count(),
                        rowsByCategory.getOrDefault(c.id(), List.of()).stream()
                            .map(toCard)
                            .toList()))
            .toList();

    return new EventViews.HomeDiscovery(
        totalLiveEvents, featured, upcoming, categories, topOrganizers);
  }

  private record HomeEventRow(
      UUID id,
      String organizerSubject,
      String title,
      UUID categoryId,
      Instant startsAt,
      Instant endsAt,
      String venueName) {}

  private static HomeEventRow mapHomeRow(ResultSet rs, int rowNum) throws SQLException {
    return new HomeEventRow(
        rs.getObject("id", UUID.class),
        rs.getString("organizer_subject"),
        rs.getString("title"),
        rs.getObject("category_id", UUID.class),
        time(rs, "starts_at"),
        time(rs, "ends_at"),
        rs.getString("venue_name"));
  }

  public EventViews.Venue createVenue(
      UUID id,
      String name,
      String address,
      String description,
      String googleMapsUrl,
      String imageUrl) {
    return jdbc.queryForObject(
        """
        INSERT INTO event_schema.tbl_venues(id,name,address,description,google_maps_url,image_url)
        VALUES (:id,:name,:address,NULLIF(:description,''),NULLIF(:googleMapsUrl,''),:imageUrl)
        RETURNING
        """
            + VENUE_COLUMNS,
        venueParameters(id, name, address, description, googleMapsUrl, imageUrl),
        EventRepository::mapVenue);
  }

  public Optional<EventViews.Venue> updateVenue(
      UUID id,
      String name,
      String address,
      String description,
      String googleMapsUrl,
      String imageUrl) {
    return jdbc
        .query(
            """
            UPDATE event_schema.tbl_venues
            SET name=COALESCE(:name,name), address=COALESCE(:address,address),
                description=CASE WHEN CAST(:description AS text) IS NULL THEN description
                                 ELSE NULLIF(:description,'') END,
                google_maps_url=CASE WHEN CAST(:googleMapsUrl AS text) IS NULL THEN google_maps_url
                                     ELSE NULLIF(:googleMapsUrl,'') END,
                image_url=COALESCE(:imageUrl,image_url)
            WHERE id=:id
            RETURNING
            """
                + VENUE_COLUMNS,
            venueParameters(id, name, address, description, googleMapsUrl, imageUrl),
            EventRepository::mapVenue)
        .stream()
        .findFirst();
  }

  private static MapSqlParameterSource venueParameters(
      UUID id,
      String name,
      String address,
      String description,
      String googleMapsUrl,
      String imageUrl) {
    return new MapSqlParameterSource("id", id)
        .addValue("name", name)
        .addValue("address", address)
        .addValue("description", description)
        .addValue("googleMapsUrl", googleMapsUrl)
        .addValue("imageUrl", imageUrl);
  }

  private static EventViews.Venue mapVenue(ResultSet rs, int row) throws SQLException {
    return new EventViews.Venue(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("address"),
        rs.getString("description"),
        rs.getString("image_url"),
        rs.getString("google_maps_url"));
  }

  private void replaceChildren(UUID id, DraftConfiguration draft) {
    jdbc.update("DELETE FROM event_schema.tbl_event_images WHERE event_id=:id", Map.of("id", id));
    if ("QUANTITY".equals(draft.mode()))
      jdbc.update("DELETE FROM event_schema.tbl_ticket_types WHERE event_id=:id", Map.of("id", id));
    jdbc.update("DELETE FROM event_schema.tbl_promotions WHERE event_id=:id", Map.of("id", id));
    for (var i : draft.images())
      jdbc.update(
          "INSERT INTO"
              + " event_schema.tbl_event_images(id,event_id,object_reference,display_order,image_role)"
              + " VALUES(:child,:event,:reference,:position,:role)",
          new MapSqlParameterSource("child", i.id())
              .addValue("event", id)
              .addValue("reference", i.objectReference())
              .addValue("position", i.displayOrder())
              .addValue("role", i.role().name()));
    for (var t : draft.ticketTypes())
      jdbc.update(
          "INSERT INTO"
              + " event_schema.tbl_ticket_types(id,event_id,name,sales_mode,sector_id,color_code,unit_price,currency,configured_quantity)"
              + " VALUES(:child,:event,:name,'QUANTITY',NULL,:color,:price,'VND',:quantity)",
          new MapSqlParameterSource("child", t.id())
              .addValue("event", id)
              .addValue("name", t.name())
              .addValue("color", t.colorCode())
              .addValue("price", t.unitPrice())
              .addValue("quantity", t.configuredQuantity()));
    for (var promotion : draft.promotions())
      jdbc.update(
          "INSERT INTO"
              + " event_schema.tbl_promotions(id,event_id,code,starts_at,ends_at,discount_kind,fixed_discount,currency,discount_rate,maximum_uses,maximum_uses_per_user)"
              + " VALUES(:child,:event,:code,:start,:end,:kind,:fixed,:currency,:rate,:uses,1)",
          new MapSqlParameterSource("child", promotion.id())
              .addValue("event", id)
              .addValue("code", promotion.code())
              .addValue("start", utc(promotion.startsAt()))
              .addValue("end", utc(promotion.endsAt()))
              .addValue("kind", promotion.kind())
              .addValue("fixed", promotion.fixedDiscount())
              .addValue("currency", promotion.fixedDiscount() == null ? null : "VND")
              .addValue("rate", promotion.discountRate())
              .addValue("uses", promotion.maximumUses()));
  }

  private static MapSqlParameterSource parameters(UUID id, DraftConfiguration d) {
    return new MapSqlParameterSource("id", id)
        .addValue("category", d.categoryId())
        .addValue("venue", d.venueId())
        .addValue("mode", d.mode())
        .addValue("title", d.title())
        .addValue("shortDescription", d.shortDescription())
        .addValue("description", d.description())
        .addValue("start", utc(d.startsAt()))
        .addValue("end", utc(d.endsAt()))
        .addValue("saleStart", utc(d.saleStartsAt()))
        .addValue("saleEnd", utc(d.saleEndsAt()))
        .addValue("limit", d.purchaseLimit());
  }

  private static EventData row(ResultSet r) throws SQLException {
    return new EventData(
        r.getObject("id", UUID.class),
        r.getString("organizer_subject"),
        r.getObject("category_id", UUID.class),
        r.getObject("venue_id", UUID.class),
        r.getString("venue_name"),
        r.getString("title"),
        r.getString("short_description"),
        r.getString("description"),
        r.getString("sales_mode"),
        r.getString("status"),
        time(r, "starts_at"),
        time(r, "ends_at"),
        time(r, "sale_starts_at"),
        time(r, "sale_ends_at"),
        r.getInt("purchase_limit"),
        r.getBigDecimal("fee_rate"),
        r.getString("approved_by"),
        time(r, "approved_at"),
        r.getLong("source_config_version"),
        r.getLong("row_version"),
        time(r, "created_at"),
        time(r, "updated_at"),
        List.of(),
        List.of(),
        List.of(),
        null);
  }

  private static EventData copy(
      EventData e,
      List<EventData.Image> i,
      List<EventData.TicketType> t,
      List<EventData.Promotion> p,
      com.flashticket.event_service.api.SeatMap map) {
    return new EventData(
        e.id(),
        e.organizer(),
        e.categoryId(),
        e.venueId(),
        e.venueName(),
        e.title(),
        e.shortDescription(),
        e.description(),
        e.mode(),
        e.status(),
        e.startsAt(),
        e.endsAt(),
        e.saleStartsAt(),
        e.saleEndsAt(),
        e.purchaseLimit(),
        e.feeRate(),
        e.approvedBy(),
        e.approvedAt(),
        e.configVersion(),
        e.rowVersion(),
        e.createdAt(),
        e.updatedAt(),
        i,
        t,
        p,
        map);
  }

  private static EventData.Image image(ResultSet r) throws SQLException {
    return new EventData.Image(
        r.getObject("id", UUID.class),
        r.getString("object_reference"),
        r.getInt("display_order"),
        EventData.ImageRole.valueOf(r.getString("image_role")));
  }

  private static EventData.TicketType type(ResultSet r) throws SQLException {
    return new EventData.TicketType(
        r.getObject("id", UUID.class),
        r.getString("name"),
        r.getBigDecimal("unit_price"),
        r.getObject("configured_quantity", Long.class),
        r.getString("color_code"),
        r.getObject("sector_id", UUID.class));
  }

  private static EventData.Promotion promotion(ResultSet r) throws SQLException {
    return new EventData.Promotion(
        r.getObject("id", UUID.class),
        r.getString("code"),
        time(r, "starts_at"),
        time(r, "ends_at"),
        r.getLong("maximum_uses"),
        r.getString("discount_kind"),
        r.getBigDecimal("fixed_discount"),
        r.getBigDecimal("discount_rate"));
  }

  private static Instant time(ResultSet r, String name) throws SQLException {
    var value = r.getTimestamp(name);
    return value == null ? null : value.toInstant();
  }

  public static OffsetDateTime utc(Instant time) {
    return time.atOffset(ZoneOffset.UTC);
  }
}
