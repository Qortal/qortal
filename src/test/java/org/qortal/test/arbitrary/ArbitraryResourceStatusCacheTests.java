package org.qortal.test.arbitrary;

import org.junit.Before;
import org.junit.Test;
import org.qortal.arbitrary.misc.Service;
import org.qortal.data.arbitrary.ArbitraryResourceData;
import org.qortal.data.arbitrary.ArbitraryResourceStatus.Status;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.test.common.Common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class ArbitraryResourceStatusCacheTests extends Common {

    @Before
    public void beforeTest() throws DataException {
        Common.useDefaultSettings();
    }

    /** The status is kept for one resource only, however its name and identifier are written. */
    @Test
    public void statusIsSavedInAnyCase() throws DataException {
        try (Repository repository = RepositoryManager.getRepository()) {
            save(repository, Service.VIDEO, "Some Name", "My-Video");
            save(repository, Service.VIDEO, "Some Name", "other-video");
            save(repository, Service.VIDEO, "Other Name", "My-Video");
            save(repository, Service.AUDIO, "Some Name", "My-Video");

            repository.getArbitraryRepository().setStatus(new ArbitraryResourceData(Service.VIDEO, "some NAME", "MY-video"), Status.DOWNLOADING);
            repository.saveChanges();

            assertEquals(Status.DOWNLOADING, getStatus(repository, Service.VIDEO, "Some Name", "My-Video"));
            assertEquals(Status.PUBLISHED, getStatus(repository, Service.VIDEO, "Some Name", "other-video"));
            assertEquals(Status.PUBLISHED, getStatus(repository, Service.VIDEO, "Other Name", "My-Video"));
            assertEquals(Status.PUBLISHED, getStatus(repository, Service.AUDIO, "Some Name", "My-Video"));

            // Nothing happens for one that isn't there
            repository.getArbitraryRepository().setStatus(new ArbitraryResourceData(Service.VIDEO, "nobody", "My-Video"), Status.READY);
            repository.saveChanges();
            assertNull(repository.getArbitraryRepository().getArbitraryResource(Service.VIDEO, "nobody", "My-Video"));
        }
    }

    private static void save(Repository repository, Service service, String name, String identifier) throws DataException {
        ArbitraryResourceData resource = new ArbitraryResourceData(service, name, identifier);
        resource.created = 1L;
        resource.size = 1;
        repository.getArbitraryRepository().save(resource);
        repository.saveChanges();
    }

    private static Status getStatus(Repository repository, Service service, String name, String identifier) throws DataException {
        return repository.getArbitraryRepository().getArbitraryResource(service, name, identifier).status.getStatus();
    }

}
