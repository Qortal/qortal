package org.qortal.test.network.message;

import org.junit.Test;
import org.qortal.network.message.GetNameMessage;
import org.qortal.network.message.Message;
import org.qortal.network.message.MessageException;
import org.qortal.test.common.Common;

import java.nio.ByteBuffer;

import static org.junit.Assert.*;

public class GetNameMessageTests extends Common {

	@Test
	public void testNameRoundTrip() throws MessageException {
		GetNameMessage messageOut = new GetNameMessage("test-name");
		Message messageIn = Message.fromByteBuffer(ByteBuffer.wrap(messageOut.toBytes()).asReadOnlyBuffer());

		assertTrue(messageIn instanceof GetNameMessage);
		assertEquals("test-name", ((GetNameMessage) messageIn).getName());
	}

}
