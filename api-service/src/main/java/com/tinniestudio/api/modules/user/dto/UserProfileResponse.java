package com.tinniestudio.api.modules.user.dto;

import com.tinniestudio.api.modules.auth.user.dto.SessionDto;
import com.tinniestudio.api.shared.entity.DomainEnums.SubscriptionStatus;
import com.tinniestudio.api.shared.entity.User;
import com.tinniestudio.api.shared.entity.UserProfile;
import com.tinniestudio.api.shared.entity.UserSubscription;

import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Getter
@Builder
public class UserProfileResponse {

        @Getter
        @Builder
        public static class SubscriptionSummary {
                private UUID subscriptionId;
                private String planName;
                private SubscriptionStatus status;
                private Instant startDate;
                private Instant endDate;
                private boolean autoRenew;

                static SubscriptionSummary from(UserSubscription sub) {
                        return SubscriptionSummary.builder()
                                        .subscriptionId(sub.getId())
                                        .planName(sub.getPlan() != null ? sub.getPlan().getName() : null)
                                        .status(sub.getStatus())
                                        .startDate(sub.getStartDate())
                                        .endDate(sub.getEndDate())
                                        .autoRenew(Boolean.TRUE.equals(sub.getAutoRenew()))
                                        .build();
                }
        }

        private UUID userId;
        private String email;
        private String firstName;
        private String lastName;
        private String displayName;
        private String avatarUrl;
        private String phoneNumber;
        private LocalDate dateOfBirth;
        private String provider;
        private boolean emailVerified;
        private String bio;
        private String languageCode;
        private String countryCode;
        private String timezone;
        private boolean notificationEmail;
        private Set<String> roles;
        private Instant createdAt;
        private SubscriptionSummary subscription;
        private DevicesDto devices;
        private Boolean canWatch;

        @Getter
        @Builder
        public static class DevicesDto {
                private int active;
                private int max;
                private List<SessionDto> sessions;
        }

        public static UserProfileResponse from(User user, UserProfile profile, UserSubscription sub,
                        List<SessionDto> sessions, UUID currentSessionId, boolean canWatch) {
                List<SessionDto> safeSessions = sessions != null ? sessions : List.of();

                // Mark the caller's own session same convention as AuthProfileResponse.of(), so
                // the
                // Manage Devices UI can exclude it from "sign out" actions regardless of which
                // endpoint
                // supplied the profile (/auth/me at login/refresh, or /users/me here).
                List<SessionDto> markedSessions = safeSessions.stream()
                                .map(s -> SessionDto.builder()
                                                .sessionId(s.getSessionId())
                                                .deviceName(s.getDeviceName())
                                                .ipAddress(s.getIpAddress())
                                                .lastUsedAt(s.getLastUsedAt())
                                                .current(currentSessionId != null
                                                                && currentSessionId.equals(s.getSessionId()))
                                                .build())
                                .collect(Collectors.toList());

                int maxDevices = (sub != null && sub.getMaxDevices() != null) ? sub.getMaxDevices() : 1;

                return UserProfileResponse.builder()
                                .userId(user.getId())
                                .email(user.getEmail())
                                .firstName(user.getFirstName())
                                .lastName(user.getLastName())
                                .displayName(user.getDisplayName())
                                .avatarUrl(user.getAvatarUrl())
                                .phoneNumber(user.getPhoneNumber())
                                .dateOfBirth(user.getDateOfBirth())
                                .provider(user.getProvider().name())
                                .emailVerified(user.isEmailVerified())
                                .bio(profile != null ? profile.getBio() : null)
                                .languageCode(profile != null ? profile.getLanguageCode() : "en")
                                .countryCode(profile != null ? profile.getCountryCode() : null)
                                .timezone(profile != null ? profile.getTimezone() : null)
                                .notificationEmail(profile == null || profile.isNotificationEmail())
                                .roles(user.getRoles().stream().map(r -> r.getName().name())
                                                .collect(Collectors.toSet()))
                                .createdAt(user.getCreatedAt())
                                .subscription(sub != null ? SubscriptionSummary.from(sub) : null)
                                .devices(DevicesDto.builder()
                                                .active(markedSessions.size())
                                                .max(maxDevices)
                                                .sessions(markedSessions)
                                                .build())
                                .canWatch(canWatch)
                                .build();
        }
}
