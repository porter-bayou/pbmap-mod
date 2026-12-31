package contour.map;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.SYNC;
import static java.nio.file.StandardOpenOption.WRITE;

/** One owner key per world, kept in the world folder. Minecraft's session lock keeps a second server out of it. */
final class ShareIdentity {
    private static final String MAP = "https://porterbayou.com/atm-map?id=";
    private static final String KEY = "identity", RECORD = "world";
    private static final int MAX_KEY_BYTES = 512, MAX_RECORD_BYTES = 32 << 10;
    private final Path root;
    final KeyPair key;
    final String id;

    /** The last answered upload and its coverage, then the coverage sent since without an answer. */
    record State(ShareClient.Upload upload, Snapshot.Coverage published, Snapshot.Coverage pending) {
        private static final State NONE = new State(null, null, null);

        /**
         * Only one coverage is ever in flight, and every accepted upload moves refreshAt.
         * A change therefore means that the pending coverage landed without a reply.
         */
        private boolean landed(ShareClient.Upload current) {
            return pending != null && current != null && !current.same(upload);
        }

        /** Whether an unanswered upload could still create or replace the map. */
        boolean mayLand(ShareClient.Upload current) { return pending != null && !landed(current); }

        /** Null when no upload is known to have landed. */
        Snapshot.Coverage covered(ShareClient.Upload current) { return landed(current) ? pending : published; }

        /** Whether the receiver would certainly refuse an upload now. */
        boolean tooSoon(long now) { return upload != null && !upload.held() && now < upload.refreshAt(); }

        /** Whether only the receiver knows if the map is still held, has become visible or has lapsed. */
        boolean unchecked() { return upload != null && upload.held(); }
    }

    private ShareIdentity(Path root, KeyPair key) {
        this.root = root;
        this.key = key;
        id = mapId(key.getPublic().getEncoded());
    }

    static boolean absent(Path root) { return Files.notExists(root.resolve(KEY), NOFOLLOW_LINKS); }

    static ShareIdentity create(Path root) throws IOException, GeneralSecurityException {
        if (absent(root)) {
            try { Files.createDirectory(root, ownerOnly(root.getParent(), true)); }
            catch (FileAlreadyExistsException exists) { /* check below */ }
            check(root, true);
            KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] pub = pair.getPublic().getEncoded(), priv = pair.getPrivate().getEncoded();
            write(root, KEY, ByteBuffer.allocate(4 + pub.length + priv.length).putInt(pub.length).put(pub).put(priv).array());
        }
        return open(root);
    }

    static ShareIdentity open(Path root) throws IOException, GeneralSecurityException {
        check(root, true);
        var data = ByteBuffer.wrap(read(root.resolve(KEY), MAX_KEY_BYTES));
        if (data.remaining() <= 4) throw new IOException();
        int length = data.getInt();
        if (length < 1 || length >= data.remaining()) throw new IOException();
        byte[] pub = new byte[length], priv = new byte[data.remaining() - length];
        data.get(pub).get(priv);
        KeyFactory factory = KeyFactory.getInstance("Ed25519");
        return new ShareIdentity(root,
                new KeyPair(factory.generatePublic(new X509EncodedKeySpec(pub)), factory.generatePrivate(new PKCS8EncodedKeySpec(priv))));
    }

    /** The receiver derives the same ID, so the link is known before the first upload. */
    static String mapId(byte[] publicKey) {
        byte[] label = "PBMap map id\n".getBytes(UTF_8);
        String hash = Stamp.sha256(ByteBuffer.allocate(label.length + publicKey.length).put(label).put(publicKey).array());
        var bytes = ByteBuffer.wrap(Stamp.HEX.parseHex(hash, 0, 32));
        return new UUID(bytes.getLong() & ~0xF000L | 0x4000L, bytes.getLong() & Long.MAX_VALUE >> 1 | Long.MIN_VALUE).toString();
    }

    URI map() { return URI.create(MAP + id); }

    /** A record written for another key says nothing about this one. */
    State state() throws IOException {
        Path file = root.resolve(RECORD);
        if (Files.notExists(file, NOFOLLOW_LINKS)) return State.NONE;
        String[] lines = new String(read(file, MAX_RECORD_BYTES), UTF_8).split("\n", -1);
        if (lines.length != 4) throw new IOException();
        return lines[0].equals(id) ? new State(upload(lines[1]), coverage(lines[2]), coverage(lines[3])) : State.NONE;
    }

    /** Record the pending coverage before sending it, so that neither a lost reply nor a failed write can lose it. */
    void record(State state) throws IOException {
        write(root, RECORD, String.join("\n", id, text(state.upload()), text(state.published()), text(state.pending())).getBytes(UTF_8));
    }

    /** Forget a pending upload that can no longer land. */
    void discard() throws IOException {
        var state = state();
        record(new State(state.upload(), state.published(), null));
    }

    /** Whether an upload sent after this time never got a reply. */
    boolean unanswered(Instant since) throws IOException {
        return state().pending() != null
                && Files.getLastModifiedTime(root.resolve(RECORD), NOFOLLOW_LINKS).toInstant().isAfter(since);
    }

    /** The key goes first, so that an interrupted deletion cannot leave the old link in use. */
    void delete() throws IOException {
        Files.delete(root.resolve(KEY));
        try (var files = Files.newDirectoryStream(root)) {
            for (Path file : files) Files.delete(file);
        }
        Files.delete(root);
    }

    private static String text(ShareClient.Upload upload) {
        return upload == null ? "" : upload.refreshAt() + (upload.held() ? " held" : "");
    }

    private static ShareClient.Upload upload(String text) {
        if (text.isEmpty()) return null;
        boolean held = text.endsWith(" held");
        return new ShareClient.Upload(Long.parseLong(held ? text.substring(0, text.length() - 5) : text), held);
    }

    private static String text(Snapshot.Coverage coverage) {
        if (coverage == null) return "";
        var base = coverage.base();
        var text = new StringBuilder().append(base.x()).append(' ').append(base.z())
                .append(' ').append(base.width()).append(' ').append(base.height());
        for (TilePos tile : coverage.extras()) text.append(' ').append(tile.x()).append(' ').append(tile.z());
        return text.toString();
    }

    private static Snapshot.Coverage coverage(String text) throws IOException {
        if (text.isEmpty()) return null;
        String[] parts = text.split(" ", -1);
        if (parts.length < 4 || parts.length % 2 != 0) throw new IOException();
        int[] numbers = new int[parts.length];
        for (int i = 0; i < parts.length; i++) numbers[i] = Integer.parseInt(parts[i]);
        List<TilePos> extras = new ArrayList<>(numbers.length / 2 - 2);
        for (int i = 4; i < numbers.length; i += 2) extras.add(new TilePos(numbers[i], numbers[i + 1]));
        return new Snapshot.Coverage(new Snapshot.Scope(numbers[0], numbers[1], numbers[2], numbers[3]), extras);
    }

    private static byte[] read(Path path, int limit) throws IOException {
        check(path, false);
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(limit + 1);
            if (data.length > limit) throw new IOException();
            return data;
        }
    }

    private static void write(Path root, String name, byte[] data) throws IOException {
        Path ready = Files.createTempFile(root, name + "-", ".tmp", ownerOnly(root, false));
        try {
            Files.write(ready, data, WRITE, SYNC, NOFOLLOW_LINKS);
            Files.move(ready, root.resolve(name), ATOMIC_MOVE, REPLACE_EXISTING);
        } finally { Files.deleteIfExists(ready); }
    }

    /** Permissions are set but never checked, because backups and archives reset them. */
    private static void check(Path path, boolean directory) throws IOException {
        if (directory ? !Files.isDirectory(path, NOFOLLOW_LINKS) : !Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException();
    }

    /** Empty where the filesystem has neither POSIX permissions nor ACLs. */
    static FileAttribute<?>[] ownerOnly(Path parent, boolean directory) throws IOException {
        var store = Files.getFileStore(parent);
        if (store.supportsFileAttributeView("posix")) return new FileAttribute<?>[] {
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"))};
        if (!store.supportsFileAttributeView("acl")) return new FileAttribute<?>[0];
        return acl(parent.getFileSystem().getUserPrincipalLookupService(), System.getProperty("user.name"));
    }

    /** Empty when the account cannot be looked up, as for some Windows service accounts. */
    static FileAttribute<?>[] acl(UserPrincipalLookupService accounts, String user) {
        UserPrincipal owner;
        try { owner = accounts.lookupPrincipalByName(user); }
        catch (IOException unknown) { return new FileAttribute<?>[0]; }
        var entries = List.of(AclEntry.newBuilder().setPrincipal(owner).setType(AclEntryType.ALLOW)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
        return new FileAttribute<?>[] {new FileAttribute<List<AclEntry>>() {
            @Override public String name() { return "acl:acl"; }
            @Override public List<AclEntry> value() { return entries; }
        }};
    }
}
