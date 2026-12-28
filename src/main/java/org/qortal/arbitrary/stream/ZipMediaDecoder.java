package org.qortal.arbitrary.stream;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;

import static org.qortal.arbitrary.stream.ZipDirectory.check;

/** Decrypts and unpacks a published zip chunk by chunk, without waiting for the next one as ZipInputStream would. Not thread safe. */
public class ZipMediaDecoder implements AutoCloseable {

    /** Data descriptor and UTF-8 (flags), deflated (method). */
    private static final int FLAGS_AND_METHOD = 0x0008_0808;
    /** The empty content of the folder and its data descriptor. */
    private static final byte[] FOLDER_CONTENT = {3, 0, 'P', 'K', 7, 8, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0};

    /** What one chunk may unpack to: some minutes of silence. */
    private static final long MAX_LENGTH_OF_CHUNK = 64 * 1024 * 1024L;

    private final ZipDirectory directory;
    private final SecretKey key;
    private final Inflater inflater = new Inflater(true);
    private final CRC32 crc = new CRC32();
    private final byte[] buffer = new byte[64 * 1024];
    private Cipher cipher;
    /** How much of the packed file is still to come. */
    private long packedRemaining;
    private long written = 0;

    public ZipMediaDecoder(ZipDirectory directory, SecretKey key) {
        this.directory = directory;
        this.key = key;
        this.packedRemaining = directory.packedSize;
    }

    /**
     * Writes what is in the next chunk.
     *
     * @param chunk the first one must include the zip's headers, as 512 KiB always do
     */
    public void decode(byte[] chunk, OutputStream out) throws IOException, GeneralSecurityException, NotStreamableException {
        byte[] zip;
        int start = 0;
        if (this.cipher == null) {
            this.cipher = Cipher.getInstance("AES/CBC/NoPadding");
            this.cipher.init(Cipher.DECRYPT_MODE, this.key, new IvParameterSpec(chunk, 0, 16));
            zip = this.cipher.update(chunk, 16, chunk.length - 16);
            start = this.checkHeaders(zip);
        } else {
            zip = this.cipher.update(chunk);
        }

        int length = (int) Math.min(zip.length - start, this.packedRemaining);
        this.packedRemaining -= length;
        this.inflater.setInput(zip, start, length);
        long maxWritten = this.written + MAX_LENGTH_OF_CHUNK;
        try {
            int count;
            while ((count = this.inflater.inflate(this.buffer)) > 0) {
                this.written += count;
                check(this.written <= this.directory.size, "file is longer than announced");
                check(this.written <= maxWritten, "too much in one chunk");
                this.crc.update(this.buffer, 0, count);
                out.write(this.buffer, 0, count);
            }
        } catch (DataFormatException e) {
            throw new NotStreamableException("Damaged zip: " + e.getMessage());
        }
    }

    /** @return where the packed file starts */
    private int checkHeaders(byte[] zip) throws NotStreamableException {
        int folderContent = this.checkHeader(zip, 0, ZipDirectory.FOLDER);
        check(Arrays.equals(zip, folderContent, ZipDirectory.FOLDER_ENTRY_LENGTH, FOLDER_CONTENT, 0, FOLDER_CONTENT.length), "folder has content");
        return this.checkHeader(zip, ZipDirectory.FOLDER_ENTRY_LENGTH, this.directory.name);
    }

    /** @return the end of the header */
    private int checkHeader(byte[] zip, int start, String name) throws NotStreamableException {
        ByteBuffer header = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        int nameStart = start + ZipEntry.LOCHDR;
        int end = nameStart + nameBytes.length;
        check(header.getInt(start) == ZipEntry.LOCSIG
                && header.getInt(start + ZipEntry.LOCFLG) == FLAGS_AND_METHOD
                && header.getInt(start + ZipEntry.LOCNAM) == nameBytes.length // And no extra field
                && Arrays.equals(zip, nameStart, end, nameBytes, 0, nameBytes.length), "header");
        return end;
    }

    /** How many bytes of the file were written so far. */
    public long getWritten() {
        return this.written;
    }

    /** To be called after the last chunk. The build makes the same checks. */
    public void finish() throws NotStreamableException {
        check(this.inflater.finished() && this.inflater.getBytesRead() == this.directory.packedSize, "wrong packed size");
        check(this.written == this.directory.size, "wrong size");
        check(this.crc.getValue() == this.directory.crc, "wrong checksum");
    }

    @Override
    public void close() {
        this.inflater.end();
    }

}
