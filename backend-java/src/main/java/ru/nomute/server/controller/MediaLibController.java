package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.model.ServerModels.NdArtistOut;
import ru.nomute.server.service.HubSessionService;
import ru.nomute.server.service.NavidromeSubsonicClient;

import java.util.List;

/**
 * Authenticated Navidrome library endpoints migrated from the Python Hub under Strangler Fig.
 */
@RestController
@RequestMapping("/api/nd")
public class MediaLibController {

    private final HubSessionService sessionService;
    private final NavidromeSubsonicClient navidrome;

    public MediaLibController(HubSessionService sessionService, NavidromeSubsonicClient navidrome) {
        this.sessionService = sessionService;
        this.navidrome = navidrome;
    }

    @GetMapping("/artists")
    public List<NdArtistOut> artists(HttpServletRequest request) {
        var user = sessionService.requireUser(request);
        return navidrome.getArtists(user);
    }
}
