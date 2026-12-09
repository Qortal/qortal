package org.qortal.data.arbitrary;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class ArbitraryResourceCache {

    /**
     * The identifier the cache tables store for the "default" resource.
     * <p>
     * {@code ArbitraryResourcesCache} and {@code ArbitraryMetadataCache} key on
     * {@code (service, name, identifier)} and cannot hold a null key component, so a resource
     * published without an identifier is stored under this literal. Because the resource data
     * objects carry a null identifier in memory, every boundary between the in-memory cache and
     * the SQL tables has to translate one into the other, and each boundary previously did that
     * with its own inline expression. Any one of them being written differently produces two cache
     * entries - or, worse, a lookup that misses a row that is present.
     * <p>
     * Routed through one pair of helpers instead, so the mapping is defined once and the compiler
     * points at every caller if the convention ever needs to change.
     */
    public static final String DEFAULT_IDENTIFIER = "default";

    /** Maps an in-memory identifier to the form stored in the cache tables. */
    public static String toStoredIdentifier(String identifier) {
        return identifier != null ? identifier : DEFAULT_IDENTIFIER;
    }

    /** Maps a stored identifier back to the in-memory form, where "default" means "no identifier". */
    public static String fromStoredIdentifier(String storedIdentifier) {
        return DEFAULT_IDENTIFIER.equals(storedIdentifier) ? null : storedIdentifier;
    }

    /**
     * service.value -> (name + "\0" + identifier) -> resource data
     *
     * The inner Map is accessed only while holding a lock on the outer ConcurrentHashMap
     * instance (i.e. synchronized (dataByService) { ... }).
     */
    private ConcurrentHashMap<Integer, Map<String, ArbitraryResourceData>> dataByService = new ConcurrentHashMap<>();
    private ConcurrentHashMap<String, Integer> levelByName = new ConcurrentHashMap<>();

    private ArbitraryResourceCache() {}

    private static ArbitraryResourceCache SINGLETON = new ArbitraryResourceCache();

    public static ArbitraryResourceCache getInstance(){
        return SINGLETON;
    }

    public ConcurrentHashMap<String, Integer> getLevelByName() {
        return levelByName;
    }

    public ConcurrentHashMap<Integer, Map<String, ArbitraryResourceData>> getDataByService() {
        return this.dataByService;
    }

    /** Compose the inner-map key from name and identifier. */
    public static String resourceKey(String name, String identifier) {
        return name + "\0" + toStoredIdentifier(identifier);
    }
}
