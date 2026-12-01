package com.wanafpay.backend.customer;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/customers/auth")
public class CustomerAuthController {

    private final CustomerAuthService service;

    public CustomerAuthController(CustomerAuthService service) {
        this.service = service;
    }

    @PostMapping("/register")
    public ResponseEntity<ChallengeResponse> register(@RequestBody Registration request) {
        return challenge(service.register(request.phone(), request.countryCode()));
    }

    @PostMapping("/register/verify")
    public ResponseEntity<AccountResponse> verifyRegistration(@RequestBody Verification request) {
        UUID customerId = service.complete(request.challengeId(), request.otp(), request.pin(),
                CustomerAuthService.Purpose.REGISTRATION);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(new AccountResponse(customerId, "PHONE_VERIFIED"));
    }

    @PostMapping("/recovery")
    public ResponseEntity<ChallengeResponse> recover(@RequestBody Recovery request) {
        return challenge(service.recover(request.phone()));
    }

    @PostMapping("/recovery/verify")
    public ResponseEntity<Void> verifyRecovery(@RequestBody Verification request) {
        service.complete(request.challengeId(), request.otp(), request.pin(),
                CustomerAuthService.Purpose.RECOVERY);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private ResponseEntity<ChallengeResponse> challenge(ChallengeResponse response) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(response);
    }

    public record Registration(String phone, String countryCode) {}
    public record Recovery(String phone) {}
    public record Verification(UUID challengeId, String otp, String pin) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChallengeResponse(UUID challengeId, int expiresInSeconds, String testOtp) {}

    public record AccountResponse(UUID customerId, String status) {}
}
