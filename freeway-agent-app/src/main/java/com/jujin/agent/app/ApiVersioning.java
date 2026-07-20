package com.jujin.agent.app;

/**
 * API versioning strategy for future-proofing the REST endpoints.
 *
 * <p>Current approach: URL path versioning (simple, explicit)
 * <ul>
 *   <li>/api/analysis/{code} — latest (current v1)</li>
 *   <li>/api/v1/analysis/{code} — explicit v1</li>
 *   <li>/api/v2/... — future versions</li>
 * </ul>
 *
 * <p><b>Compatibility strategy</b>:
 * <ul>
 *   <li>Breaking changes require new version (/api/v2/...)</li>
 *   <li>Non-breaking changes can go to existing version</li>
 *   <li>/api/* always points to latest stable version</li>
 *   <li>Deprecated versions supported for 6 months minimum</li>
 * </ul>
 *
 * <p><b>Breaking vs Non-breaking</b>:
 * <pre>
 * Breaking changes:
 * - Removing/renaming fields
 * - Changing field types
 * - Adding required parameters
 * - Changing response structure
 *
 * Non-breaking changes:
 * - Adding optional parameters
 * - Adding new fields to response
 * - Adding new endpoints
 * - Bug fixes
 * </pre>
 *
 * <p><b>Migration path</b>:
 * <pre>
 * 1. Announce deprecation (add @Deprecated, update docs)
 * 2. Provide migration guide
 * 3. Support both versions for 6 months
 * 4. Remove deprecated version
 * </pre>
 *
 * <p><b>Usage</b>:
 * <pre>
 * // Register both latest and versioned routes
 * routes.add(Route.get("/api/analysis/{code}", AnalysisHandler.class));
 * routes.add(Route.get("/api/v1/analysis/{code}", AnalysisHandler.class));
 *
 * // When v2 is ready
 * routes.add(Route.get("/api/v2/analysis/{code}", AnalysisV2Handler.class));
 * // /api/* now points to v2
 * routes.add(Route.get("/api/analysis/{code}", AnalysisV2Handler.class));
 * </pre>
 */
public final class ApiVersioning {

    private ApiVersioning() {}

    /**
     * Current API version.
     */
    public static final String CURRENT_VERSION = "v1";

    /**
     * API version prefix for explicit versioning.
     */
    public static final String VERSION_PREFIX = "/api/v1";

    /**
     * Latest API prefix (no version in URL).
     */
    public static final String LATEST_PREFIX = "/api";

    /**
     * Check if a version is still supported.
     *
     * @param version version string (e.g., "v1", "v2")
     * @return true if supported
     */
    public static boolean isSupported(String version) {
        return switch (version) {
            case "v1" -> true;
            // case "v2" -> true; // Add when v2 is ready
            default -> false;
        };
    }

    /**
     * Get deprecation notice for a version.
     *
     * @param version version string
     * @return deprecation notice, or null if not deprecated
     */
    public static String getDeprecationNotice(String version) {
        return switch (version) {
            // Example for future deprecation:
            // case "v1" -> "API v1 is deprecated. Please migrate to v2 by 2027-01-01.";
            default -> null;
        };
    }

    /**
     * Create versioned path.
     *
     * @param version version string (e.g., "v1")
     * @param path endpoint path (e.g., "/analysis/{code}")
     * @return versioned path (e.g., "/api/v1/analysis/{code}")
     */
    public static String versionedPath(String version, String path) {
        return "/api/" + version + (path.startsWith("/") ? path : "/" + path);
    }

    /**
     * Create latest path (no version).
     *
     * @param path endpoint path
     * @return latest path (e.g., "/api/analysis/{code}")
     */
    public static String latestPath(String path) {
        return LATEST_PREFIX + (path.startsWith("/") ? path : "/" + path);
    }
}
