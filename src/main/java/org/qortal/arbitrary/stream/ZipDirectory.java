package org.qortal.arbitrary.stream;

import org.qortal.utils.ZipUtils;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.zip.ZipEntry;

/**
 * What the end of a published zip tells about the file in it. Only the exact forms that ZipUtils writes for a single
 * file are accepted (the entry "data/", then the file, deflated or stored as it is), so that we never unpack anything
 * else than the build, which doesn't look at the directory.
 */
public class ZipDirectory {

    static final String FOLDER = "data/";
    /** The length of the folder's entry at the start of the zip: header, name, empty content, data descriptor. */
    static final int FOLDER_ENTRY_LENGTH = ZipEntry.LOCHDR + FOLDER.length() + 2 + ZipEntry.EXTHDR;

    /** Media hardly gets smaller in a zip. */
    private static final int MAX_SIZE_RATIO = 8;

    /** With the folder. */
    final String name;
    final long size;
    final long packedSize;
    final long crc;
    /** Whether the file is in the zip as it is. */
    final boolean isStored;
    /** Where the packed file ends in the zip. */
    final long packedEnd;

    private ZipDirectory(String name, long size, long packedSize, long crc, boolean isStored, long packedEnd) {
        this.name = name;
        this.size = size;
        this.packedSize = packedSize;
        this.crc = crc;
        this.isStored = isStored;
        this.packedEnd = packedEnd;
    }

    /**
     * Reads the last chunk, and the one before it if the last one is too short.
     *
     * @return null if a chunk that is needed isn't there
     */
    public static ZipDirectory read(ChunkFiles chunks, SecretKey key, long now)
            throws IOException, GeneralSecurityException, NotStreamableException {
        int last = chunks.getCount() - 1;
        byte[] end = chunks.read(last, now);
        if (end == null) {
            return null;
        }
        ZipDirectory directory = ZipDirectory.parse(end, chunks.getSize(), key);
        if (directory == null) {
            byte[] previous = chunks.read(last - 1, now);
            if (previous == null) {
                return null;
            }
            byte[] both = Arrays.copyOf(previous, previous.length + end.length);
            System.arraycopy(end, 0, both, previous.length, end.length);
            directory = ZipDirectory.parse(both, chunks.getSize(), key);
            check(directory != null, "directory not found");
        }
        return directory;
    }

    /**
     * @param end the end of the encrypted zip, a multiple of 16 bytes
     * @param encryptedSize the size of all of it
     * @return null if a longer end is needed
     */
    public static ZipDirectory parse(byte[] end, long encryptedSize, SecretKey key)
            throws GeneralSecurityException, NotStreamableException {
        // In CBC mode a block is decrypted with the one before it, so we don't get the first one
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(end, 0, 16));
        byte[] bytes;
        try {
            bytes = cipher.doFinal(end, 16, end.length - 16);
        } catch (BadPaddingException e) {
            throw new NotStreamableException("Unable to decrypt the end");
        }
        ByteBuffer zip = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        // Where these bytes start in the zip, which itself starts after the 16 bytes of the IV
        long offset = encryptedSize - end.length;

        int endRecord = bytes.length - ZipEntry.ENDHDR;
        if (endRecord < 0) {
            return null;
        }
        check(zip.getInt(endRecord) == ZipEntry.ENDSIG, "no end record");
        long directoryStart = unsignedInt(zip, endRecord + ZipEntry.ENDOFF) - offset;
        if (directoryStart < ZipEntry.EXTHDR) {
            return null;
        }
        check(directoryStart + ZipEntry.CENHDR + FOLDER.length() + ZipEntry.CENHDR <= endRecord, "not one file in a folder");

        int folderEntry = (int) directoryStart;
        int fileEntry = folderEntry + ZipEntry.CENHDR + FOLDER.length();
        int nameLength = Short.toUnsignedInt(zip.getShort(fileEntry + ZipEntry.CENNAM));
        long crc = unsignedInt(zip, fileEntry + ZipEntry.CENCRC);
        long packedSize = unsignedInt(zip, fileEntry + ZipEntry.CENSIZ);
        long size = unsignedInt(zip, fileEntry + ZipEntry.CENLEN);
        // A file over 4 GiB has an extra field here, and is left to the build
        check(zip.getInt(folderEntry) == ZipEntry.CENSIG
                && fileEntry + ZipEntry.CENHDR + nameLength == endRecord, "not one file in a folder");

        boolean isStored = zip.getShort(fileEntry + ZipEntry.CENHOW) == ZipEntry.STORED;
        int packedEnd = folderEntry;
        if (isStored) {
            // The build uses the header of the file instead, which ZipMediaDecoder compares with this
            check(packedSize == size, "stored with another size");
        } else {
            // The build uses the data descriptor instead, which is right before the directory
            int descriptor = folderEntry - ZipEntry.EXTHDR;
            check(zip.getInt(descriptor) == ZipEntry.EXTSIG
                    && unsignedInt(zip, descriptor + ZipEntry.EXTCRC) == crc
                    && unsignedInt(zip, descriptor + ZipEntry.EXTSIZ) == packedSize
                    && unsignedInt(zip, descriptor + ZipEntry.EXTLEN) == size,
                    "directory and data descriptor differ");
            packedEnd = descriptor;
        }
        check(FOLDER_ENTRY_LENGTH + ZipEntry.LOCHDR + nameLength + packedSize == offset + packedEnd, "more than one file");
        check(size > 0 && size <= encryptedSize * MAX_SIZE_RATIO, "file of " + size + " bytes");

        String name = new String(bytes, fileEntry + ZipEntry.CENHDR, nameLength, StandardCharsets.UTF_8);
        // Or the name before the file could be a longer one, and the file start later than its end tells
        check(name.getBytes(StandardCharsets.UTF_8).length == nameLength, "name isn't UTF-8");
        check(name.startsWith(FOLDER) && name.length() > FOLDER.length() && name.indexOf('/', FOLDER.length()) < 0, "not one file in a folder");
        return new ZipDirectory(name, size, packedSize, crc, isStored, offset + packedEnd);
    }

    private static long unsignedInt(ByteBuffer zip, int index) {
        return Integer.toUnsignedLong(zip.getInt(index));
    }

    static void check(boolean isRight, String problem) throws NotStreamableException {
        if (!isRight) {
            throw new NotStreamableException("Unusual zip: " + problem);
        }
    }

    public long getSize() {
        return this.size;
    }

    /** Whether the file is in the zip as it is, so that every byte of it has its place there. */
    public boolean isStored() {
        return this.isStored;
    }

    /** The file that the build makes if it unpacks the zip into this folder. */
    public File getFile(File folder) throws IOException {
        return ZipUtils.newFile(folder, new ZipEntry(this.name));
    }

}
