package com.github.mattiasgreen.wiremock.netem.engine;

import com.github.mattiasgreen.wiremock.netem.matcher.CidrMatcher;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;

/**
 * Socket-level client IP and CIDR subnet matcher for TCP connections.
 * Thin {@code java.net} adapter delegating pure IP/CIDR matching to {@link CidrMatcher}.
 */
public final class SourceIpMatcher {

    private SourceIpMatcher() {}

    /**
     * Checks if the given client socket matches the configured client IP or CIDR block.
     *
     * @param clientSocket the incoming client socket
     * @param configuredIp the target IP or CIDR (e.g., "127.0.0.1", "10.0.0.0/8"). If null/blank, matches all.
     * @return true if the socket matches or if configuredIp is blank
     */
    public static boolean matches(Socket clientSocket, String configuredIp) {
        if (configuredIp == null || configuredIp.isBlank()) {
            return true;
        }
        if (clientSocket == null || clientSocket.getInetAddress() == null) {
            return false;
        }
        return matches(clientSocket.getInetAddress(), configuredIp.trim());
    }

    /**
     * Checks if the given InetAddress matches the configured client IP or CIDR block.
     *
     * @param address    the client's InetAddress
     * @param configured the target IP or CIDR
     * @return true if matches
     */
    public static boolean matches(InetAddress address, String configured) {
        if (configured == null || configured.isBlank()) {
            return true;
        }
        if (address == null) {
            return false;
        }

        String target = configured.trim();
        if (CidrMatcher.matches(address.getAddress(), target)) {
            return true;
        }
        if (target.indexOf('/') >= 0 || CidrMatcher.parseIp(target).isPresent()) {
            return false;
        }
        if (address.getHostAddress().equalsIgnoreCase(target)) {
            return true;
        }

        try {
            InetAddress targetAddr = InetAddress.getByName(target);
            return address.equals(targetAddr);
        } catch (UnknownHostException ignored) {
            return false;
        }
    }
}
