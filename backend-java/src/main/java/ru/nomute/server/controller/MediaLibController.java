package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.http.HttpStatus;
import ru.nomute.server.service.HubApiException;
import java.util.Map;
import java.util.ArrayList;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.model.ServerModels.NdArtistOut;
import ru.nomute.server.service.HubSessionService;
import ru.nomute.server.service.MediaLibraryService;
import ru.nomute.server.service.NavidromeSubsonicClient;

import java.util.List;

/**
 * Authenticated Navidrome library endpoints migrated from the Python Hub under Strangler Fig.
 */
@RestController
@RequestMapping("/api/nd")
public class MediaLibController {

    private final HubSessionService sessionService;
    private final MediaLibraryService library;
    private final NavidromeSubsonicClient navidrome;

    public MediaLibController(HubSessionService sessionService, NavidromeSubsonicClient navidrome, MediaLibraryService library) {
        this.sessionService = sessionService;
        this.library = library;
        this.navidrome = navidrome;
    }

    @GetMapping("/artists")
    public List<NdArtistOut> artists(HttpServletRequest request) {
        var user = sessionService.requireUser(request);
        return navidrome.getArtists(user);
    }
    private static final List<String> ALBUM_LISTS = List.of("recent", "frequent", "newest", "starred",
            "alphabeticalByName", "alphabeticalByArtist", "random");

    @GetMapping("/artists/{id}")
    public ObjectNode artist(@PathVariable String id, HttpServletRequest request) {
        return navidrome.getArtist(sessionService.requireUser(request), id);
    }

    @GetMapping("/albums")
    public List<ObjectNode> albums(HttpServletRequest request) {
        var user = sessionService.requireUser(request);
        var errors = new ArrayList<Map<String, Object>>();
        var offset = integerQuery(request, "offset", 0, 0, null, errors);
        var size = integerQuery(request, "size", 50, 1, 500, errors);
        if (!errors.isEmpty()) throw new QueryValidationException(errors);
        String[] types = request.getParameterValues("type");
        String type = types == null ? "alphabeticalByName" : types[types.length - 1];
        if (!ALBUM_LISTS.contains(type)) {
            throw new HubApiException(HttpStatus.UNPROCESSABLE_ENTITY, "type: one of " + String.join(", ", ALBUM_LISTS));
        }
        return navidrome.getAlbums(user, type, size.intValueExact(), offset);
    }

    @GetMapping("/albums/{id}")
    public ObjectNode album(@PathVariable String id, HttpServletRequest request) {
        return library.album(request, id);
    }

    @GetMapping("/liked")
    public ObjectNode liked(HttpServletRequest request) {
        return library.liked(request);
    }

    @GetMapping("/home")
    public ObjectNode home(HttpServletRequest request) {
        return navidrome.getHome(sessionService.requireUser(request));
    }

    @GetMapping("/cover/{id}")
    public ResponseEntity<byte[]> cover(@PathVariable String id, HttpServletRequest request) {
        var user = sessionService.requireUser(request);
        var errors = new ArrayList<Map<String, Object>>();
        Integer size = request.getParameter("size") == null ? null : integerQuery(request, "size", 0, 32, 1500, errors).intValue();
        if (!errors.isEmpty()) throw new QueryValidationException(errors);
        return navidrome.getCover(user, id, size);
    }

    private static java.math.BigInteger integerQuery(HttpServletRequest request, String name, int fallback, int min, Integer max,
                                    List<Map<String, Object>> errors) {
        String[] values = request.getParameterValues(name);
        if (values == null) return java.math.BigInteger.valueOf(fallback);
        String raw = values[values.length - 1];
        java.math.BigInteger value;
        try {
            String cleaned = raw.strip();
            if (!cleaned.matches("[+-]?[0-9](?:_?[0-9])*(?:\\.0+)?")) throw new NumberFormatException();
            value = new java.math.BigDecimal(cleaned.replace("_", "")).toBigIntegerExact();
        } catch (NumberFormatException | ArithmeticException ex) {
            errors.add(Map.of("type", "int_parsing", "loc", List.of("query", name), "input", raw,
                    "msg", "Input should be a valid integer, unable to parse string as an integer"));
            return java.math.BigInteger.valueOf(fallback);
        }
        if (value.compareTo(java.math.BigInteger.valueOf(min)) < 0 || (max != null && value.compareTo(java.math.BigInteger.valueOf(max)) > 0)) {
            boolean low = value.compareTo(java.math.BigInteger.valueOf(min)) < 0;
            errors.add(Map.of("type", low ? "greater_than_equal" : "less_than_equal", "loc", List.of("query", name),
                    "input", raw, "msg", "Input should be " + (low ? "greater than or equal to " : "less than or equal to ") + (low ? min : max),
                    "ctx", Map.of(low ? "ge" : "le", low ? min : max)));
        }
        return value;
    }

    private static class QueryValidationException extends RuntimeException {
        final List<Map<String, Object>> errors;
        QueryValidationException(List<Map<String, Object>> errors) { this.errors = errors; }
    }

    @ExceptionHandler(QueryValidationException.class)
    public ResponseEntity<?> invalidQuery(QueryValidationException ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.errors));
    }
}
