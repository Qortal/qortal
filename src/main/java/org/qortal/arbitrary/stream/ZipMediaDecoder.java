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
    private static final int DEFLATED = 0x0008_0808;
    /** Only UTF-8 (flags), stored (method): the build can't read a stored file with a data descriptor. */
    private static final int STORED = 0x0000_0800;
    /** The empty content of the folder and its data descriptor. */
    private static final byte[] FOLDER_CONTENT = {3, 0, 'P', 'K', 7, 8, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0};

    /** What one chunk may unpack to: some minutes of silence. */
    private static final long MAX_LENGTH_OF_CHUNK = 64 * 1024 * 1024L;

    private final ZipDirectory directory;
    private final SecretKey key;
    /** Null if the file is stored as it is. */
    private final Inflater inflater;
    private final CRC32 crc = new CRC32();
    private final byte[] buffer = new byte[64 * 1024];
    private Cipher cipher;
    private int fileStart;
    /** How much of the packed file is still to come. */
    private long packedRemaining;
    private long written = 0;

    public ZipMediaDecoder(ZipDirectory directory, SecretKey key) {
        this.directory = directory;
        this.key = key;
        this.inflater = directory.isStored ? null : new Inflater(true);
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
            this.fileStart = start;
        } else {
            zip = this.cipher.update(chunk);
        }

        int length = (int) Math.min(zip.length - start, this.packedRemaining);
        this.packedRemaining -= length;
        if (this.directory.isStored) {
            this.written += length;
            this.crc.update(zip, start, length);
            out.write(zip, start, length);
            return;
        }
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
        ByteBuffer header = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int folderContent = this.checkHeader(header, 0, ZipDirectory.FOLDER, DEFLATED);
        int start = ZipDirectory.FOLDER_ENTRY_LENGTH;
        check(Arrays.equals(zip, folderContent, start, FOLDER_CONTENT, 0, FOLDER_CONTENT.length), "folder has content");
        int end = this.checkHeader(header, start, this.directory.name, this.directory.isStored ? STORED : DEFLATED);
        // Without a data descriptor, the build uses what is here
        check(!this.directory.isStored
                || header.getInt(start + ZipEntry.LOCCRC) == (int) this.directory.crc
                && header.getInt(start + ZipEntry.LOCSIZ) == (int) this.directory.packedSize
                && header.getInt(start + ZipEntry.LOCLEN) == (int) this.directory.size, "directory and header differ");
        return end;
    }

    /** @return the end of the header */
    private int checkHeader(ByteBuffer header, int start, String name, int flagsAndMethod) throws NotStreamableException {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        int nameStart = start + ZipEntry.LOCHDR;
        int end = nameStart + nameBytes.length;
        check(header.getInt(start) == ZipEntry.LOCSIG
                && header.getInt(start + ZipEntry.LOCFLG) == flagsAndMethod
                && header.getInt(start + ZipEntry.LOCNAM) == nameBytes.length // And no extra field
                && Arrays.equals(header.array(), nameStart, end, nameBytes, 0, nameBytes.length), "header");
        return end;
    }

    /** Where the packed file starts in the zip: after its header, so this is known when the first chunk is decoded. */
    public int getFileStart() {
        return this.fileStart;
    }

    /** How many bytes of the file were written so far. */
    public long getWritten() {
        return this.written;
    }

    /** To be called after the last chunk. The build makes the same checks. */
    public void finish() throws NotStreamableException {
        check(this.directory.isStored || this.inflater.finished() && this.inflater.getBytesRead() == this.directory.packedSize,
                "wrong packed size");
        check(this.written == this.directory.size, "wrong size");
        check(this.crc.getValue() == this.directory.crc, "wrong checksum");
    }

    @Override
    public void close() {
        if (this.inflater != null) {
            this.inflater.end();
        }
    }

}
