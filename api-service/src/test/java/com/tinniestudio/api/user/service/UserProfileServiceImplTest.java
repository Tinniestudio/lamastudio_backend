package com.tinniestudio.api.modules.user.service;

import com.tinniestudio.api.modules.auth.service.EmailService;
import com.tinniestudio.api.modules.auth.user.service.SessionService;
import com.tinniestudio.api.modules.billing.repository.UserSubscriptionRepository;
import com.tinniestudio.api.modules.billing.service.CapabilityService;
import com.tinniestudio.api.modules.user.dto.AvatarConfirmRequest;
import com.tinniestudio.api.modules.user.dto.UpdateProfileRequest;
import com.tinniestudio.api.modules.user.repository.UserProfileRepository;
import com.tinniestudio.api.modules.user.repository.UserRepository;
import com.tinniestudio.api.shared.config.AppProperties;
import com.tinniestudio.api.shared.entity.User;
import com.tinniestudio.api.shared.entity.UserProfile;
import com.tinniestudio.api.shared.storage.StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class UserProfileServiceImplTest {

    @Mock
    private UserRepository userRepository;
    @Mock
    private UserProfileRepository userProfileRepository;
    @Mock
    private SessionService sessionService;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private EmailService emailService;
    @Mock
    private StorageService storageService;
    @Mock
    private UserSubscriptionRepository userSubscriptionRepository;
    @Mock
    private CapabilityService capabilityService;

    private AppProperties appProperties;
    private UserProfileServiceImpl service;

    @BeforeEach
    void setUp() {
        // Cdn.baseUrl defaults to "http://localhost:3000" via its own field initializer
        // no
        // override needed; only confirmAvatarUpload_sendsEmail below depends on it.
        appProperties = new AppProperties();
        service = new UserProfileServiceImpl(
                userRepository,
                userProfileRepository,
                sessionService,
                passwordEncoder,
                emailService,
                storageService,
                appProperties,
                userSubscriptionRepository,
                capabilityService);
    }

    private User buildUser(UUID userId) {
        User user = new User();
        user.setId(userId);
        user.setEmail("jane@example.com");
        user.setFirstName("Jane");
        return user;
    }

    @Test
    @DisplayName("updateProfile: sends a profile-updated email after saving")
    void updateProfile_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        UserProfile profile = new UserProfile();
        profile.setUser(user);

        UpdateProfileRequest request = new UpdateProfileRequest();
        request.setFirstName("Janet");

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userProfileRepository.findByUserId(userId)).thenReturn(Optional.of(profile));
        when(userSubscriptionRepository.findByUserIdAndStatus(eq(userId), any())).thenReturn(Optional.empty());
        when(sessionService.getActiveSessions(userId)).thenReturn(java.util.List.of());
        when(capabilityService.canWatch(userId)).thenReturn(false);

        service.updateProfile(userId, request);

        assertThat(user.getFirstName()).isEqualTo("Janet");
        verify(emailService).sendProfileUpdatedEmail(eq("jane@example.com"), any());
    }

    @Test
    @DisplayName("setAvatarByUrl: sends an avatar-updated email after saving")
    void setAvatarByUrl_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.setAvatarByUrl(userId, "https://example.com/avatar.png");

        assertThat(user.getAvatarUrl()).isEqualTo("https://example.com/avatar.png");
        verify(emailService).sendAvatarUpdatedEmail(eq("jane@example.com"), any());
    }

    @Test
    @DisplayName("confirmAvatarUpload: sends an avatar-updated email after saving")
    void confirmAvatarUpload_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        AvatarConfirmRequest request = new AvatarConfirmRequest();
        request.setStorageKey("avatars/" + userId + "/photo.jpg");

        when(storageService.objectExists(request.getStorageKey())).thenReturn(true);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        String cdnUrl = service.confirmAvatarUpload(userId, request);

        // AppProperties.Cdn.baseUrl defaults to "http://localhost:3000" (see
        // AppProperties.java)
        // confirmAvatarUpload reads appProperties.getCdn().getBaseUrl(), not the
        // top-level baseUrl
        // set above, so the expected prefix here is the Cdn default, left unset
        // deliberately.
        assertThat(cdnUrl).isEqualTo("http://localhost:3000/" + request.getStorageKey());
        verify(emailService).sendAvatarUpdatedEmail(eq("jane@example.com"), any());
    }
}