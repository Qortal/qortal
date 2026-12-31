package org.qortal.test.block;

import org.junit.After;
import org.junit.Test;
import org.qortal.block.BlockChain;
import org.qortal.repository.DataException;
import org.qortal.test.common.Common;

import java.io.File;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Every test chain config must load, so that a new feature trigger can't silently break the tests that use them. */
public class TestChainConfigTests extends Common {

	@After
	public void afterTest() throws DataException {
		// Loading a config replaces the current one, so put the default back for whichever test runs next
		Common.useDefaultSettings();
	}

	@Test
	public void testEveryTestChainConfigLoads() {
		File directory = new File(Common.class.getClassLoader().getResource("test-chain-v2.json").getPath()).getParentFile();
		String[] filenames = directory.list((dir, name) -> name.startsWith("test-chain-v2") && name.endsWith(".json"));
		assertNotNull(filenames);
		assertTrue("Expected several test chain configs", filenames.length > 1);
		Arrays.sort(filenames);

		StringBuilder failures = new StringBuilder();
		for (String filename : filenames) {
			try {
				BlockChain.fileInstance(directory.getPath() + File.separator, filename);
			} catch (RuntimeException e) {
				failures.append(String.format("%n%s: %s", filename, e.getMessage()));
			}
		}

		assertEquals("Test chain configs that don't load", "", failures.toString());
	}

}
