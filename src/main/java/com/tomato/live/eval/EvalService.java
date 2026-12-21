package com.tomato.live.eval;

import com.tomato.live.auth.AuthService;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.UserRole;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvalService {

    private final AuthService authService;
    private final JwtService jwtService;

    public EvalService(AuthService authService, JwtService jwtService) {
        this.authService = authService;
        this.jwtService = jwtService;
    }

    @Transactional
    public EvalDtos.CreateActorsResponse createActors(EvalDtos.CreateActorsRequest request) {
        int riderCount = request.riders() != null ? request.riders() : 0;
        int restaurantCount = request.restaurants() != null ? request.restaurants() : 0;
        int customerCount = request.customers() != null ? request.customers() : 0;
        int capacity = request.riderCapacity() != null ? request.riderCapacity() : 2;
        double baseLat = request.near().lat();
        double baseLng = request.near().lng();
        String batchTag = UUID.randomUUID().toString().substring(0, 8);

        List<EvalDtos.RiderActor> riders = new ArrayList<>(riderCount);
        for (int i = 0; i < riderCount; i++) {
            UUID userId = UUID.randomUUID();
            String email = "eval-rider-" + batchTag + "-" + i + "@eval.tomato.local";
            authService.insertEvalUser(userId, email, "Eval Rider " + i, UserRole.RIDER);
            UUID riderId = authService.createRiderProfile(userId, capacity);
            String token = jwtService.issueToken(new AuthenticatedUser(userId, email, UserRole.RIDER, riderId));
            riders.add(new EvalDtos.RiderActor(riderId, token, capacity));
        }

        List<EvalDtos.RestaurantActor> restaurants = new ArrayList<>(restaurantCount);
        for (int i = 0; i < restaurantCount; i++) {
            UUID userId = UUID.randomUUID();
            String email = "eval-rest-" + batchTag + "-" + i + "@eval.tomato.local";
            authService.insertEvalUser(userId, email, "Eval Restaurant " + i, UserRole.RESTAURANT);
            double lat = jitterCoord(baseLat, 0.008);
            double lng = jitterCoord(baseLng, 0.008);
            UUID restaurantId = authService.createRestaurantProfile(userId, "Eval Kitchen " + i, lat, lng);
            String token = jwtService.issueToken(new AuthenticatedUser(userId, email, UserRole.RESTAURANT, restaurantId));
            restaurants.add(new EvalDtos.RestaurantActor(restaurantId, token));
        }

        List<EvalDtos.CustomerActor> customers = new ArrayList<>(customerCount);
        for (int i = 0; i < customerCount; i++) {
            UUID userId = UUID.randomUUID();
            String email = "eval-cust-" + batchTag + "-" + i + "@eval.tomato.local";
            authService.insertEvalUser(userId, email, "Eval Customer " + i, UserRole.CUSTOMER);
            String token = jwtService.issueToken(new AuthenticatedUser(userId, email, UserRole.CUSTOMER, userId));
            customers.add(new EvalDtos.CustomerActor(userId, token));
        }

        return new EvalDtos.CreateActorsResponse(riders, restaurants, customers);
    }

    private double jitterCoord(double base, double maxDeltaDegrees) {
        double value = base + ThreadLocalRandom.current().nextDouble(-maxDeltaDegrees, maxDeltaDegrees);
        return Math.max(-89.9, Math.min(89.9, value));
    }
}
