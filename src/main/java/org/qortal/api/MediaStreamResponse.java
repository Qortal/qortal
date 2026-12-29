package org.qortal.api;

import org.apache.commons.io.IOUtils;
import org.eclipse.jetty.server.InclusiveByteRange;
import org.qortal.arbitrary.exception.MissingDataException;
import org.qortal.controller.arbitrary.ArbitraryDataStream;
import org.qortal.controller.arbitrary.ArbitraryDataStream.State;
import org.qortal.controller.arbitrary.WaitingRequests;

import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Answers a player that asks for a part of a video or audio file which is still being downloaded.
 * Players stop for good at any HTTP error, but ask again if an answer is cut off after some bytes.
 */
public class MediaStreamResponse {

	/** One range, as players ask for it. */
	private static final Pattern RANGE = Pattern.compile("bytes=(\\d{1,18}-\\d{0,18}|-\\d{1,18})");
	/** During the download, a range without an end is answered up to this length. Players ask for the rest by themselves. */
	private static final int MAX_OPEN_RANGE = 2 * 1024 * 1024;

	// Together about half of a server's threads
	private static final int MAX_STARTING_REQUESTS = 60;
	private static final int MAX_PLAYING_REQUESTS = 40;

	// Only tests change them. Reverse proxies often give up after 60 seconds
	static long startTimeout = 55 * 1000L;
	static long dataTimeout = 20 * 1000L;
	/** Without the metadata after two searches, which are 15 seconds apart, probably nobody has the data. */
	static long searchTimeout = 20 * 1000L;

	public static boolean isPlayerRequest(HttpServletRequest request) {
		String range = request.getHeader("Range");
		return request.getMethod().equals("GET") && range != null && RANGE.matcher(range).matches();
	}

	/** As every player asks first. A download that goes on where it was cut off asks for the rest. */
	public static boolean isFromStart(HttpServletRequest request) {
		return request.getHeader("Range").startsWith("bytes=0-");
	}

	/**
	 * @return false if nothing was sent, and the resource has to be built
	 * @throws MissingDataException if nothing was sent, and the data isn't available
	 */
	public static boolean send(HttpServletRequest request, HttpServletResponse response, ServletContext context,
			ArbitraryDataStream stream) throws InterruptedException, MissingDataException {
		boolean isStart = isFromStart(request);
		WaitingRequests waitingRequests = getWaitingRequests(context, isStart ? MAX_STARTING_REQUESTS : MAX_PLAYING_REQUESTS);
		long started = System.nanoTime();
		try {
			if (stream.awaitOpen(isStart ? searchTimeout : dataTimeout, isStart ? startTimeout : dataTimeout, waitingRequests)) {
				try (SeekableByteChannel channel = stream.open()) {
					if (sendRange(request, response, context, stream, channel)) {
						return true;
					}
				}
			}
			if (stream.getState() == State.ENDED) {
				return false;
			}
			if (isStart || stream.getState() == State.CANCELLED) {
				throw new MissingDataException();
			}
			if (System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(dataTimeout)) {
				askAgain(request, response);
			} else {
				// It had to give way, and would push out the next one at once
				closeConnection(response);
			}
			return true;
		} catch (IOException e) {
			// The client has left. Or the build has moved the file before we could open it, and nothing was sent yet
			return response.isCommitted();
		}
	}

	/** One for each limit. Each server has its own, so that the visitors of a public gateway don't push out the requests of the node's owner. */
	static WaitingRequests getWaitingRequests(ServletContext context, int limit) {
		String attribute = WaitingRequests.class.getName() + limit;
		synchronized (MediaStreamResponse.class) {
			WaitingRequests waitingRequests = (WaitingRequests) context.getAttribute(attribute);
			if (waitingRequests == null) {
				waitingRequests = new WaitingRequests(limit);
				context.setAttribute(attribute, waitingRequests);
			}
			return waitingRequests;
		}
	}

	/** @return false if nothing was sent, because the first byte didn't come */
	private static boolean sendRange(HttpServletRequest request, HttpServletResponse response, ServletContext context,
			ArbitraryDataStream stream, SeekableByteChannel channel) throws IOException, InterruptedException {
		long size = stream.getSize();
		List<InclusiveByteRange> ranges = InclusiveByteRange.satisfiableRanges(request.getHeaders("Range"), size);
		if (ranges == null) {
			response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
			response.setHeader("Content-Range", InclusiveByteRange.to416HeaderRangeString(size));
			response.setContentLength(0);
			response.flushBuffer();
			return true;
		}

		long position = ranges.get(0).getFirst();
		long last = ranges.get(0).getLast();
		// In this order, as the build may take the file in between
		if (request.getHeader("Range").endsWith("-") && !stream.areChunksThere() && stream.getState() != State.TAKEN) {
			last = Math.min(last, position + MAX_OPEN_RANGE - 1);
		}
		WaitingRequests waitingRequests = getWaitingRequests(context, MAX_PLAYING_REQUESTS);
		// Before the header: Firefox gives up if no byte follows it
		if (stream.awaitBytes(position, dataTimeout, waitingRequests) <= 0) {
			return false;
		}

		String mimeType = context.getMimeType(stream.getFilename());
		response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
		response.setHeader("Accept-Ranges", "bytes");
		response.setHeader("Content-Range", new InclusiveByteRange(position, last).toHeaderRangeString(size));
		response.setContentType(mimeType != null ? mimeType : "application/octet-stream");
		response.setContentLengthLong(last - position + 1);
		response.flushBuffer();

		byte[] buffer = new byte[64 * 1024];
		channel.position(position);
		while (position <= last) {
			long available = stream.awaitBytes(position, dataTimeout, waitingRequests);
			if (available <= 0) {
				closeConnection(response);
				return true;
			}
			int length = (int) Math.min(buffer.length, Math.min(available, last - position + 1));
			IOUtils.readFully(channel, ByteBuffer.wrap(buffer, 0, length));
			response.getOutputStream().write(buffer, 0, length);
			response.flushBuffer();
			position += length;
		}
		return true;
	}

	/** Sends the player to the same address. A closed connection would be a final error behind a proxy, which answers 502 then. */
	private static void askAgain(HttpServletRequest request, HttpServletResponse response) throws IOException {
		String path = request.getRequestURI();
		String query = request.getQueryString();
		response.setStatus(HttpServletResponse.SC_TEMPORARY_REDIRECT);
		// Relative, as a proxy may have changed the rest
		response.setHeader("Location", "./" + path.substring(path.lastIndexOf('/') + 1) + (query != null ? "?" + query : ""));
		response.setContentLength(0);
		response.flushBuffer();
	}

	private static void closeConnection(HttpServletResponse response) throws IOException {
		// For -1, Jetty closes it without sending an error
		response.sendError(-1);
	}

}
