package com.strangequark.vpnservice.vpn;

import com.strangequark.vpnservice.device.*;
import com.strangequark.vpnservice.utility.JwtUtility;
import com.strangequark.vpnservice.utility.QrCodeUtility;
import com.strangequark.vpnservice.utility.WireGuardControlUtility;
import com.strangequark.vpnservice.utility.WireGuardPeer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class VpnServiceTest {
    @Mock
    private VpnDeviceRepository vpnDeviceRepository;
    @Mock
    private JwtUtility jwtUtility;
    @Mock
    private WireGuardControlUtility wireGuardControlUtility;
    @Mock
    private QrCodeUtility qrCodeUtility;
    private VpnService vpnService;

    @BeforeEach
    public void setup() {
        vpnService = new VpnService(vpnDeviceRepository);
        ReflectionTestUtils.setField(vpnService, "jwtUtility", jwtUtility);
        ReflectionTestUtils.setField(vpnService, "wireGuardControlUtility", wireGuardControlUtility);
        ReflectionTestUtils.setField(vpnService, "qrCodeUtility", qrCodeUtility);
        ReflectionTestUtils.setField(vpnService, "authserviceIntegration", false);
        ReflectionTestUtils.setField(vpnService, "vpnEndpoint", "vpn.example.com:51820");
        ReflectionTestUtils.setField(vpnService, "vpnClientAllowedIps", "");
        ReflectionTestUtils.setField(vpnService, "vpnNetworkPrefix", "10.8.0");
    }

    @Test
    public void missingRequiredFieldsReturnBadRequest() {
        for(String deviceName : new String[]{null, "", " "}) {
            VpnDeviceRequest request = new VpnDeviceRequest();
            request.setDeviceName(deviceName);

            ResponseEntity<?> response = vpnService.createDevice(request);

            assertEquals(400, response.getStatusCode().value());
            assertEquals("Device name is required", response.getBody());
        }

        VpnDeviceRequest request = new VpnDeviceRequest();
        List<ResponseEntity<?>> deviceResponses = List.of(
                vpnService.revokeDevice(request),
                vpnService.revokeAdminDevice(request),
                vpnService.rotateDevice(request)
        );

        for(ResponseEntity<?> response : deviceResponses) {
            assertEquals(400, response.getStatusCode().value());
            assertEquals("Device ID is required", response.getBody());
        }

        ResponseEntity<?> response = vpnService.revokeUserDevices(request);
        assertEquals(400, response.getStatusCode().value());
        assertEquals("User ID is required", response.getBody());
        verifyNoInteractions(vpnDeviceRepository, wireGuardControlUtility, qrCodeUtility);
    }

    @Test
    public void missingDeviceReturnsNotFound() {
        UUID deviceId = UUID.randomUUID();
        VpnDeviceRequest request = new VpnDeviceRequest();
        request.setDeviceId(deviceId);
        when(vpnDeviceRepository.findById(deviceId)).thenReturn(Optional.empty());

        List<ResponseEntity<?>> responses = List.of(
                vpnService.revokeDevice(request),
                vpnService.revokeAdminDevice(request),
                vpnService.rotateDevice(request)
        );

        for(ResponseEntity<?> response : responses) {
            assertEquals(404, response.getStatusCode().value());
            assertEquals("VPN device not found", response.getBody());
        }

        verifyNoInteractions(wireGuardControlUtility);
        verify(vpnDeviceRepository, never()).delete(any(VpnDevice.class));
        verify(vpnDeviceRepository, never()).save(any(VpnDevice.class));
    }

    @Test
    public void deviceWithoutMatchingOwnerReturnsForbidden() {
        UUID deviceId = UUID.randomUUID();
        VpnDeviceRequest request = new VpnDeviceRequest();
        request.setDeviceId(deviceId);
        ReflectionTestUtils.setField(vpnService, "authserviceIntegration", true);
        when(jwtUtility.extractId()).thenReturn(UUID.randomUUID().toString());

        for(UUID ownerId : new UUID[]{UUID.randomUUID(), null}) {
            VpnDevice device = new VpnDevice(ownerId, "laptop", "public-key", "10.8.0.2");
            when(vpnDeviceRepository.findById(deviceId)).thenReturn(Optional.of(device));

            List<ResponseEntity<?>> responses = List.of(
                    vpnService.revokeDevice(request),
                    vpnService.rotateDevice(request)
            );

            for(ResponseEntity<?> response : responses) {
                assertEquals(403, response.getStatusCode().value());
                assertEquals("VPN device does not belong to requesting user", response.getBody());
            }
        }

        verifyNoInteractions(wireGuardControlUtility);
        verify(vpnDeviceRepository, never()).delete(any(VpnDevice.class));
        verify(vpnDeviceRepository, never()).save(any(VpnDevice.class));
    }

    @Test
    public void wireGuardFailuresReturnBadGateway() {
        UUID deviceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        VpnDevice device = new VpnDevice(userId, "laptop", "public-key", "10.8.0.2");
        VpnDeviceRequest request = new VpnDeviceRequest();
        request.setDeviceName("laptop");
        request.setDeviceId(deviceId);
        request.setUserId(userId);
        ResourceAccessException failure = new ResourceAccessException("Connection refused");

        when(vpnDeviceRepository.findAll()).thenReturn(List.of(device));
        when(vpnDeviceRepository.findById(deviceId)).thenReturn(Optional.of(device));
        when(vpnDeviceRepository.findAllByUserId(userId)).thenReturn(List.of(device));
        when(wireGuardControlUtility.createPeer(anyString())).thenThrow(failure);
        doThrow(failure).when(wireGuardControlUtility).removePeer("public-key", "10.8.0.2");

        List<ResponseEntity<?>> responses = List.of(
                vpnService.createDevice(request),
                vpnService.revokeDevice(request),
                vpnService.revokeAdminDevice(request),
                vpnService.rotateDevice(request),
                vpnService.revokeUserDevices(request)
        );

        for(ResponseEntity<?> response : responses) {
            assertEquals(502, response.getStatusCode().value());
            assertEquals("WireGuard control service is unavailable", response.getBody());
        }

        verify(vpnDeviceRepository, never()).delete(any(VpnDevice.class));
        verify(vpnDeviceRepository, never()).save(any(VpnDevice.class));
    }

    @Test
    public void databaseFailuresReturnInternalServerError() {
        UUID deviceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        VpnDeviceRequest request = new VpnDeviceRequest();
        request.setDeviceName("laptop");
        request.setDeviceId(deviceId);
        request.setUserId(userId);
        DataAccessResourceFailureException failure =
                new DataAccessResourceFailureException("Internal database connection details");

        when(vpnDeviceRepository.findAll()).thenThrow(failure);
        when(vpnDeviceRepository.findById(deviceId)).thenThrow(failure);
        when(vpnDeviceRepository.findAllByUserId(userId)).thenThrow(failure);

        List<ResponseEntity<?>> responses = List.of(
                vpnService.createDevice(request),
                vpnService.revokeDevice(request),
                vpnService.revokeAdminDevice(request),
                vpnService.rotateDevice(request),
                vpnService.revokeUserDevices(request)
        );

        for(ResponseEntity<?> response : responses) {
            assertEquals(500, response.getStatusCode().value());
            assertFalse(response.getBody().toString().contains("Internal database connection details"));
        }

        verifyNoInteractions(wireGuardControlUtility);
    }

    @Test
    public void createDeviceReturnsOneTimeConfiguration() {
        VpnDeviceRequest request = new VpnDeviceRequest();
        request.setDeviceName("laptop");
        WireGuardPeer peer = new WireGuardPeer();
        peer.setPrivateKey("private-key");
        peer.setPublicKey("public-key");
        peer.setServerPublicKey("server-key");
        when(vpnDeviceRepository.findAll()).thenReturn(List.of());
        when(wireGuardControlUtility.createPeer("10.8.0.2")).thenReturn(peer);
        when(qrCodeUtility.createQrCode(anyString())).thenReturn("data:image/png;base64,test-qr-code");
        when(vpnDeviceRepository.save(any(VpnDevice.class))).thenAnswer(invocation -> {
            VpnDevice vpnDevice = invocation.getArgument(0);
            vpnDevice.setId(UUID.randomUUID());
            return vpnDevice;
        });

        ResponseEntity<?> response = vpnService.createDevice(request);

        assertEquals(200, response.getStatusCode().value());
        VpnConfigurationResponse body = (VpnConfigurationResponse) response.getBody();
        assertNotNull(body);
        assertTrue(body.getConfiguration().contains("PrivateKey = private-key"));
        assertTrue(body.getConfiguration().contains("Address = 10.8.0.2/32"));
        assertTrue(body.getConfiguration().contains("DNS = 10.8.0.1"));
        assertTrue(body.getConfiguration().contains("AllowedIPs = 10.8.0.0/24"));
        assertTrue(body.getConfiguration().contains("[Interface]\nPrivateKey"));
        assertFalse(body.getConfiguration().contains("\\n"));
        assertEquals("data:image/png;base64,test-qr-code", body.getQrCode());
        verify(wireGuardControlUtility).createPeer("10.8.0.2");
    }

    @Test
    public void revokeDeviceRemovesWireGuardPeerAndDevice() {
        UUID deviceId = UUID.randomUUID();
        VpnDevice vpnDevice = new VpnDevice(null, "laptop", "public-key", "10.8.0.2");
        vpnDevice.setId(deviceId);
        VpnDeviceRequest request = new VpnDeviceRequest();
        request.setDeviceId(deviceId);
        when(vpnDeviceRepository.findById(deviceId)).thenReturn(java.util.Optional.of(vpnDevice));

        ResponseEntity<?> response = vpnService.revokeDevice(request);

        assertEquals(200, response.getStatusCode().value());
        verify(wireGuardControlUtility).removePeer("public-key", "10.8.0.2");
        verify(vpnDeviceRepository).delete(vpnDevice);
    }

    @Test
    public void revokeAdminDeviceRemovesWireGuardPeerAndDevice() {
        UUID userId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        VpnDevice vpnDevice = new VpnDevice(userId, "laptop", "public-key", "10.8.0.2");
        vpnDevice.setId(deviceId);
        VpnDeviceRequest request = new VpnDeviceRequest();
        request.setDeviceId(deviceId);
        when(vpnDeviceRepository.findById(deviceId)).thenReturn(java.util.Optional.of(vpnDevice));

        ResponseEntity<?> response = vpnService.revokeAdminDevice(request);

        assertEquals(200, response.getStatusCode().value());
        verify(wireGuardControlUtility).removePeer("public-key", "10.8.0.2");
        verify(vpnDeviceRepository).delete(vpnDevice);
    }

    @Test
    public void deviceResponseIncludesUserId() {
        UUID userId = UUID.randomUUID();
        VpnDevice vpnDevice = new VpnDevice(userId, "laptop", "public-key", "10.8.0.2");

        VpnDeviceResponse response = new VpnDeviceResponse(vpnDevice);

        assertEquals(userId, response.getUserId());
    }
}
