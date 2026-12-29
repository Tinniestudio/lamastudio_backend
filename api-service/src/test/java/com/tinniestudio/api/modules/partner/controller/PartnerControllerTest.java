package com.tinniestudio.api.modules.partner.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinniestudio.api.modules.admin.dto.PartnerApplicationResponse;
import com.tinniestudio.api.modules.admin.service.PartnerApplicationService;
import com.tinniestudio.api.modules.content.dto.CreateContentRequest;
import com.tinniestudio.api.modules.contenttype.dto.ContentTypeResponse;
import com.tinniestudio.api.modules.partner.dto.*;
import com.tinniestudio.api.modules.user.service.UserDetailsServiceImpl;
import com.tinniestudio.api.shared.security.jwt.JwtAuthenticationFilter;
import com.tinniestudio.api.shared.security.jwt.JwtTokenProvider;
import com.tinniestudio.api.modules.partner.service.PartnerService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = PartnerController.class)
@AutoConfigureMockMvc(addFilters = false)
class PartnerControllerTest {

    static final String PARTNER_ID = "00000000-0000-0000-0000-000000000010";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ObjectMapper objectMapper;
    @MockBean
    PartnerService partnerService;
    @MockBean
    PartnerApplicationService applicationService;
    @MockBean
    JwtTokenProvider jwtTokenProvider;
    @MockBean
    JwtAuthenticationFilter jwtAuthenticationFilter;
    @MockBean
    UserDetailsServiceImpl userDetailsService;

    PartnerProfileResponse sampleProfile() {
        return new PartnerProfileResponse(
                UUID.randomUUID(),
                UUID.fromString(PARTNER_ID),
                "Acme Corp",
                "https://acme.com",
                "We make great content",
                "https://cdn.test/logo.png",
                BigDecimal.valueOf(70),
                true);
    }

    PartnerApplicationResponse sampleApplication() {
        return new PartnerApplicationResponse(
                UUID.randomUUID(),
                UUID.fromString(PARTNER_ID),
                "Acme Corp",
                "We make great content",
                "https://acme.com",
                "PENDING",
                null,
                null,
                null,
                Instant.now());
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void apply_returns201() throws Exception {
        PartnerApplicationRequest req = new PartnerApplicationRequest();
        req.setCompanyName("Acme Corp");
        req.setDescription("We make great content");
        req.setWebsiteUrl("https://acme.com");

        when(applicationService.apply(any(), any(), any())).thenReturn(sampleApplication());

        mockMvc.perform(post("/partners/applications")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.companyName").value("Acme Corp"));
    }

    @Test
    void apply_anonymous_returns201() throws Exception {
        PartnerApplicationRequest req = new PartnerApplicationRequest();
        req.setCompanyName("Acme Corp");
        req.setEmail("anon@example.com");
        req.setPassword("Str0ng!Pass");
        req.setFirstName("Anon");
        req.setLastName("Applicant");

        when(applicationService.apply(any(), any(), any())).thenReturn(sampleApplication());

        // Deliberately no @WithMockUser proves this endpoint's controller layer doesn't
        // require a populated principal to execute.
        mockMvc.perform(post("/partners/applications")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.companyName").value("Acme Corp"));
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "USER")
    void getMyApplication_returns200() throws Exception {
        when(applicationService.getByUserId(any())).thenReturn(sampleApplication());

        mockMvc.perform(get("/partners/applications/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING"));
    }

    @Test
    void getMyApplication_requiresAuth_returns401WithoutPrincipal() throws Exception {
        // No @WithMockUser. This is a WebMvcTest with addFilters=false, so
        // @PreAuthorize is
        // never evaluated here (see getMyApplication_isAnnotatedIsAuthenticated for
        // that
        // coverage) the 401 below comes from CurrentUser.id(principal) throwing
        // AuthenticationCredentialsNotFoundException on a null principal, caught by
        // GlobalExceptionHandler. Real regression guard on that null-handling, just not
        // on
        // the annotation.
        mockMvc.perform(get("/partners/applications/me"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("getMyApplication is annotated isAuthenticated()  not the class-level " +
            "hasRole('PARTNER') default, which would lock out the very applicants this endpoint " +
            "exists for. This is a structural check on the security annotation itself: @WebMvcTest " +
            "doesn't load SecurityConfig's @EnableMethodSecurity, so @PreAuthorize isn't actually " +
            "evaluated in this slice  an end-to-end 401/403 assertion here would silently pass " +
            "regardless of the annotation's value.")
    void getMyApplication_isAnnotatedIsAuthenticated() throws Exception {
        var method = PartnerController.class.getMethod(
                "getMyApplication", org.springframework.security.core.userdetails.UserDetails.class);
        var preAuthorize = method.getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class);

        org.assertj.core.api.Assertions.assertThat(preAuthorize).isNotNull();
        org.assertj.core.api.Assertions.assertThat(preAuthorize.value()).isEqualTo("isAuthenticated()");
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void getProfile_returns200() throws Exception {
        when(partnerService.getProfile(any())).thenReturn(sampleProfile());

        mockMvc.perform(get("/partners/profile"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.companyName").value("Acme Corp"));
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void updateProfile_returns200() throws Exception {
        UpdatePartnerProfileRequest req = new UpdatePartnerProfileRequest();
        req.setCompanyName("Updated Corp");
        req.setBio("New bio");

        when(partnerService.updateProfile(any(), any())).thenReturn(sampleProfile());

        mockMvc.perform(patch("/partners/profile")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.companyName").isString());
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void updateProfile_withLogoUrl_returns200() throws Exception {
        // Logo upload has no dedicated multipart endpoint anymore the client completes
        // the
        // standard presigned-upload flow (uploadType=PARTNER_LOGO) and PATCHes the
        // resulting
        // URL here, same as Content.posterUrl/thumbnailUrl.
        when(partnerService.updateProfile(any(), any())).thenReturn(sampleProfile());

        mockMvc.perform(patch("/partners/profile")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"logoUrl\":\"https://cdn.test/logo.png\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.companyName").value("Acme Corp"));
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void getDashboard_returns200() throws Exception {
        PartnerDashboardResponse dashboard = new PartnerDashboardResponse(5L, 2L, 1L, 1000L, 5000L);
        when(partnerService.getDashboard(any())).thenReturn(dashboard);

        mockMvc.perform(get("/partners/dashboard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publishedContentCount").value(5));
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void getUploads_returns200() throws Exception {
        PartnerUploadSummaryResponse upload = new PartnerUploadSummaryResponse(
                UUID.randomUUID(), "VIDEO", UUID.randomUUID(), "path/to/file",
                "video.mp4", "COMPLETED", 1024L, Instant.now());
        when(partnerService.getUploads(any(), any())).thenReturn(new PageImpl<>(List.of(upload)));

        mockMvc.perform(get("/partners/uploads"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void getContents_returns200() throws Exception {
        when(partnerService.listContents(any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of()));

        mockMvc.perform(get("/partners/contents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void createContent_returns201() throws Exception {
        PartnerContentResponse created = samplePartnerContent();
        when(partnerService.createContent(any(), any())).thenReturn(created);

        CreateContentRequest req = new CreateContentRequest(
                "My Movie", UUID.randomUUID(),
                null, null, null, null, null, null, null, "movies");

        mockMvc.perform(post("/partners/contents")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.title").value("My Movie"));
    }

    @Test
    @WithMockUser(username = PARTNER_ID, roles = "PARTNER")
    void updateContent_returns200() throws Exception {
        UUID contentId = UUID.randomUUID();
        when(partnerService.updateContent(any(), org.mockito.ArgumentMatchers.eq(contentId), any()))
                .thenReturn(samplePartnerContent());

        mockMvc.perform(patch("/partners/contents/" + contentId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Updated Title\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("My Movie"));
    }

    private PartnerContentResponse samplePartnerContent() {
        return new PartnerContentResponse(
                UUID.randomUUID(), "My Movie", "my-movie", "desc", "short",
                new ContentTypeResponse(UUID.randomUUID(), "Movie", "movie", "SINGLE_VIDEO", 0, true),
                "movies",
                "DRAFT", "NOT_RATED",
                null, null, null,
                false, false, 0L, 0L,
                null, null, null,
                BigDecimal.ZERO, 0,
                List.of(), null, null);
    }
}
