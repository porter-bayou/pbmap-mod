package pbmap.map;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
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
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.SYNC;
import static java.nio.file.StandardOpenOption.WRITE;

/** One owner key per installation. The lock also serializes local world binding with publishing. */
final class ShareIdentity implements AutoCloseable {
    private static final int MAX_BINDING_BYTES = 32 << 10;

    /** What the shared map covers. Older releases recorded only the side, so their coverage is null. */
    record Shared(int side, Snapshot.Coverage coverage) {}

    enum Earlier { NONE, SAME, OTHER }
    private final Path root;
    private final Access access;
    private final FileChannel lock;
    final KeyPair key;

    private ShareIdentity(Path root, Access access, FileChannel lock, KeyPair key) {
        this.root = root;
        this.access = access;
        this.lock = lock;
        this.key = key;
    }

    static boolean absent(Path root) { return Files.notExists(root.resolve("identity"), NOFOLLOW_LINKS); }

    static ShareIdentity open(Path root) throws IOException, GeneralSecurityException {
        Access access = Access.at(root.getParent());
        try { Files.createDirectory(root, access.mode(true)); } catch (FileAlreadyExistsException exists) { /* check below */ }
        access.check(root, true);
        Path file = root.resolve("identity");
        if (absent(root)) {
            KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] pub = pair.getPublic().getEncoded(), priv = pair.getPrivate().getEncoded();
            byte[] data = ByteBuffer.allocate(4 + pub.length + priv.length).putInt(pub.length).put(pub).put(priv).array();
            Path ready = Files.createTempFile(root, "key-", ".tmp", access.mode(false));
            try {
                Files.write(ready, data, WRITE, NOFOLLOW_LINKS);
                try { Files.createLink(file, ready); } catch (FileAlreadyExistsException exists) { /* use the winner */ }
            } finally { Files.deleteIfExists(ready); }
        }
        access.check(file, false);
        FileChannel lock = FileChannel.open(file, READ, WRITE, NOFOLLOW_LINKS);
        try {
            if (lock.tryLock() == null) throw new IOException();
            ByteBuffer data = ByteBuffer.allocate(513);
            while (data.hasRemaining() && lock.read(data) > 0) { /* read through the channel holding the lock */ }
            if (data.position() <= 4 || !data.hasRemaining()) throw new IOException();
            data.flip();
            int length = data.getInt();
            if (length < 1 || length >= data.remaining()) throw new IOException();
            byte[] pub = new byte[length], priv = new byte[data.remaining() - length];
            data.get(pub).get(priv);
            KeyFactory factory = KeyFactory.getInstance("Ed25519");
            return new ShareIdentity(root, access, lock,
                    new KeyPair(factory.generatePublic(new X509EncodedKeySpec(pub)), factory.generatePrivate(new PKCS8EncodedKeySpec(priv))));
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            lock.close();
            throw failure;
        }
    }

    /** Null when the current map does not belong to this world. */
    Shared shared(String world, ShareClient.Link current) throws IOException {
        String binding = binding();
        if (!binding.startsWith(world + ":")) return null;
        String[] lines = binding.split("\n", -1);
        int side = Integer.parseInt(lines[0].substring(world.length() + 1));
        if (side < 0 || side > Snapshot.MAX_SIDE) throw new IOException();
        Snapshot.Coverage published = null;
        if (lines.length != 1) {
            if (lines.length != 4) throw new IOException();
            published = coverage(lines[2]);
            var pending = coverage(lines[3]);
            if (!lines[1].isEmpty() && !lines[1].startsWith(current.id() + " ")) return null;
            // Only one coverage is ever in flight, and every accepted upload moves refreshAt.
            // A change therefore means that the pending coverage landed without a reply.
            if (pending != null && !lines[1].equals(revision(current))) return new Shared(0, pending);
        }
        if (published == null && side == 0) throw new IOException();
        return new Shared(side, published);
    }

    /** Whether an unanswered upload could still replace this revision of the map, and whether it has the same coverage. */
    Earlier earlier(String world, ShareClient.Link current, Snapshot.Coverage coverage) throws IOException {
        String[] lines = binding().split("\n", -1);
        if (lines.length != 4 || lines[3].isEmpty() || !lines[1].equals(revision(current))) return Earlier.NONE;
        return lines[0].startsWith(world + ":") && lines[3].equals(text(coverage)) ? Earlier.SAME : Earlier.OTHER;
    }

    /** Whether a binding file exists now. Its map may since have expired or been revoked. */
    boolean bound() { return !Files.notExists(root.resolve("world"), NOFOLLOW_LINKS); }

    /** Whether a first upload sent after this time never got a reply. */
    boolean unanswered(Instant since) throws IOException {
        return earlier("", null, null) != Earlier.NONE
                && Files.getLastModifiedTime(root.resolve("world"), NOFOLLOW_LINKS).toInstant().isAfter(since);
    }

    /** Forget a pending upload that can no longer land. */
    void discard(String world, ShareClient.Link current, Shared published) throws IOException {
        if (current == null) Files.deleteIfExists(root.resolve("world"));
        else bind(world, current, published, null);
    }

    private String binding() throws IOException {
        Path file = root.resolve("world");
        if (Files.notExists(file, NOFOLLOW_LINKS)) return "";
        access.check(file, false);
        return new String(read(file, MAX_BINDING_BYTES), UTF_8);
    }

    private static String revision(ShareClient.Link link) { return link == null ? "" : link.id() + " " + link.refreshAt(); }

    /** Record the pending coverage before sending it, so that neither a lost reply nor a failed write can lose it. */
    void bind(String world, ShareClient.Link link, Shared published, Snapshot.Coverage pending) throws IOException {
        String binding = String.join("\n", world + ":" + (published == null ? 0 : published.side()),
                revision(link), text(published == null ? null : published.coverage()), text(pending));
        Path ready = Files.createTempFile(root, "world-", ".tmp", access.mode(false));
        try {
            Files.writeString(ready, binding, UTF_8, WRITE, SYNC, NOFOLLOW_LINKS);
            Files.move(ready, root.resolve("world"), ATOMIC_MOVE, REPLACE_EXISTING);
        } finally { Files.deleteIfExists(ready); }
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
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(limit + 1);
            if (data.length > limit) throw new IOException();
            return data;
        }
    }

    @Override public void close() throws IOException { lock.close(); }

    private record Access(AclEntry ownerOnly) {
        static Access at(Path parent) throws IOException {
            var store = Files.getFileStore(parent);
            if (store.supportsFileAttributeView("posix")) return new Access(null);
            if (!store.supportsFileAttributeView("acl")) throw new IOException();
            var owner = parent.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
            return new Access(AclEntry.newBuilder().setPrincipal(owner).setType(AclEntryType.ALLOW)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
        }

        FileAttribute<?> mode(boolean directory) {
            if (ownerOnly == null) return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return new FileAttribute<List<AclEntry>>() {
                @Override public String name() { return "acl:acl"; }
                @Override public List<AclEntry> value() { return List.of(ownerOnly); }
            };
        }

        void check(Path path, boolean directory) throws IOException {
            if (directory ? !Files.isDirectory(path, NOFOLLOW_LINKS) : !Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException();
            if (ownerOnly == null) {
                if (!Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).equals(mode(directory).value())) throw new IOException();
            } else if (!Files.getOwner(path, NOFOLLOW_LINKS).equals(ownerOnly.principal())
                    || !Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW_LINKS).getAcl().equals(List.of(ownerOnly))) {
                throw new IOException();
            }
        }
    }
}
