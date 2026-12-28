import json
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path


LINTER = Path(__file__).resolve().parents[1] / 'lint' / 'java_lint.py'
DIAGNOSTIC = re.compile(r'(.+):(\d+): ([a-z-]+): (.+)')
PRECEDING = {'mixin-return-inject', 'mixin-hot-handler-size', 'mixin-json-bijection'}

# Mark diagnostic lines without inserting lint directives into the failing fixtures.
VIOLATIONS = {
    'src/main/java/example/HotMixin.java': '''
        package example;
        import java.util.List;
        import java.util.regex.Pattern;
        import org.spongepowered.asm.mixin.Mixin;
        import org.spongepowered.asm.mixin.injection.At;
        import org.spongepowered.asm.mixin.injection.Inject;
        import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

        @Mixin(Target.class)
        class HotMixin {
            @Deprecated // !mixin-return-inject
            @Inject(method = "answer", at = @At("RETURN"), cancellable = true)
            private void replaceAnswer(CallbackInfo ci) { ci.cancel(); }

            @Deprecated // !mixin-hot-handler-size
            @Inject(method = "tick", at = @At("HEAD"))
            private void onTick(CallbackInfo ci) {
                HOT_BODY
            }

            @Inject(method = "tick", at = @At(value = "HEAD"))
            private void allocate(CallbackInfo ci) {
                Object fresh = new Object(); // !mixin-hot-alloc
                List.of(1).stream(); // !mixin-hot-alloc
                Pattern.compile("x"); // !mixin-hot-alloc
                String.format("%s", fresh); // !mixin-hot-alloc
                touch();
            }

            @WrapMethod(method = "sample")
            Object wrapped() { return new int[6]; } // !mixin-hot-alloc

            @WrapOperation(method = "search")
            Object operation() { return new Object(); } // !mixin-hot-alloc

            @ModifyReturnValue(method = "search")
            Object returned() { return new Object(); } // !mixin-hot-alloc

            @Unique
            private Object touch() { return new Object(); }
        }
    '''.replace('                HOT_BODY\n', '                touch();\n' * 19),
    'src/share/java/example/ReadCommand.java': '''
        package example;
        import java.nio.file.Files;
        import java.nio.file.Path;
        class ReadCommand {
            void run(Path path) throws Exception {
                Files.readString(path); // !tick-thread-blocking-io
            }
        }
    ''',
    'src/share/java/example/RemoteCommands.java': '''
        package example;
        import java.net.http.HttpClient;
        import java.net.http.HttpRequest;
        import java.net.http.HttpResponse;
        import java.util.concurrent.CompletableFuture;
        class RemoteCommands {
            void run(HttpClient client, HttpRequest request, CompletableFuture<?> future) throws Exception {
                client.send(request, HttpResponse.BodyHandlers.discarding()); // !tick-thread-blocking-io
                Thread.sleep(5); // !tick-thread-blocking-io
                future.join(); // !tick-thread-blocking-io
            }
        }
    ''',
    'src/main/java/example/Events.java': '''
        package example;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import net.neoforged.bus.api.SubscribeEvent;
        import net.neoforged.neoforge.event.tick.ServerTickEvent;
        import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent;
        class Events {
            @SubscribeEvent
            void tick(ServerTickEvent.Post event) throws Exception {
                Files.readString(Path.of("tick")); // !tick-thread-blocking-io
            }
            @SubscribeEvent
            void joined(PlayerLoggedInEvent event) throws Exception {
                Files.readString(Path.of("player")); // !tick-thread-blocking-io
            }
        }
    ''',
    'src/main/java/example/Parser.java': '''
        package example;
        import java.util.regex.Pattern;
        class Parser {
            void read(Iterable<String> inputs) {
                for (String input : inputs) {
                    CODEC.parse(OPS, input); // !loop-heavy-parse
                    Pattern.compile(input); // !loop-heavy-parse
                    input.matches("x"); // !loop-heavy-parse
                }
                while (more()) {
                    CODEC.parse(OPS, "value"); // !loop-heavy-parse
                }
                do {
                    Pattern.compile("x"); // !loop-heavy-parse
                } while (more());
                for (int i = 0; i < 10; i++) {
                    "literal".matches("x"); // !loop-heavy-parse
                }
            }
        }
    ''',
    'src/main/java/example/Resources.java': '''
        package example;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import java.util.zip.Deflater;
        import java.util.zip.Inflater;
        class Resources {
            void read(Path path) throws Exception {
                var entries = Files.list(path); // !unclosed-resource
                var paths = Files.walk(path); // !unclosed-resource
                var directory = Files.newDirectoryStream(path); // !unclosed-resource
            }
            void encode(Deflater other) {
                var encoder = new Deflater(); // !unclosed-resource
                try { encoder.finish(); } finally { other.end(); }
            }
            void decode() {
                var decoder = new Inflater(); // !unclosed-resource
                decoder.end();
            }
        }
    ''',
    'src/main/java/example/Cache.java': '''
        package example;
        import java.util.LinkedHashMap;
        class Cache {
            final Object entries = new LinkedHashMap<String, String>(16, 0.75f, true); // !unbounded-access-cache
        }
    ''',
    'src/main/java/example/Counters.java': '''
        package example;
        class Counters {
            private volatile int count;
            void update() {
                count++; // !non-atomic-volatile
                --count; // !non-atomic-volatile
                this.count += 2; // !non-atomic-volatile
                count -= 2; // !non-atomic-volatile
                count *= 2; // !non-atomic-volatile
            }
        }
    ''',
    'src/main/java/example/Zip.java': '''
        package example;
        import java.io.ByteArrayOutputStream;
        import java.util.zip.DeflaterOutputStream;
        import java.util.zip.GZIPOutputStream;
        class Zip {
            void deflate() throws Exception {
                var bytes = new ByteArrayOutputStream(); // !default-baos-deflater
                try (var zip = new DeflaterOutputStream(bytes)) { zip.write(1); }
            }
            void gzip() throws Exception {
                var bytes = new ByteArrayOutputStream(); // !default-baos-deflater
                try (var zip = new GZIPOutputStream(bytes)) { zip.write(1); }
            }
        }
    ''',
    'src/main/java/example/MetadataStore.java': '''
        package example;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import java.nio.file.attribute.BasicFileAttributes;
        class MetadataStore {
            void read(Path path) throws Exception {
                Files.isRegularFile(path); // !storage-symlink-safety
                Files.isDirectory(path); // !storage-symlink-safety
                Files.readAttributes(path, BasicFileAttributes.class); // !storage-symlink-safety
                try (var input = Files.newInputStream(path)) {} // !storage-symlink-safety
            }
        }
    ''',
    'src/share/java/example/OmittedMixin.java': '''
        package example;
        import org.spongepowered.asm.mixin.Mixin;
        @Deprecated // !mixin-json-bijection
        @Mixin(Target.class)
        class OmittedMixin {}
    ''',
    'src/main/java/example/LargeFile.java': '\n'.join([
        'class LargeFile { // !file-line-cap',
        *(f'    int field{i};' for i in range(599)),
        '}',
    ]),
    'src/main/java/example/Broad.java': '''
        @SuppressWarnings("all") // !broad-suppress
        class Broad {}
    ''',
}

CLEAN = {
    'src/share/java/example/SafeMixin.java': '''
        package example;
        import org.spongepowered.asm.mixin.Mixin;
        import org.spongepowered.asm.mixin.injection.At;
        import org.spongepowered.asm.mixin.injection.Inject;
        import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

        @Mixin(Target.class)
        class SafeMixin {
            @Inject(method = "answer", at = @At("RETURN"), cancellable = false)
            private void observe(CallbackInfo ci) {}

            @Inject(method = "answer", at = @At("HEAD"), cancellable = true)
            private void guard(CallbackInfo ci) {
                // A comment and blank lines do not make the handler too big.

                HOT_BODY
            }

            private Object touch() { return new Object(); }

            @Mixin(OtherTarget.class)
            static class NestedMixin {}
        }
    '''.replace('                HOT_BODY\n', '                touch();\n' * 18),
    'src/main/java/example/SafeWorker.java': '''
        package example;
        import java.io.ByteArrayOutputStream;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import java.util.LinkedHashMap;
        import java.util.Map;
        import java.util.concurrent.atomic.AtomicInteger;
        import java.util.regex.Pattern;
        import java.util.zip.Deflater;
        import java.util.zip.GZIPOutputStream;
        import java.util.zip.Inflater;
        import net.neoforged.bus.api.SubscribeEvent;
        import net.neoforged.neoforge.event.tick.ServerTickEvent;
        @SuppressWarnings("unchecked")
        class SafeWorker {
            final String text = "// lint-ok: nonexistent-rule is only a string";
            volatile int count;
            final AtomicInteger atomic = new AtomicInteger();
            final Map<String, String> insertionOrder = new LinkedHashMap<>(16, 0.75f, false);
            final Map<String, String> bounded = new LinkedHashMap<>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > 32;
                }
            };

            @SubscribeEvent
            void tick(ServerTickEvent.Post event) { atomic.incrementAndGet(); }

            void shadow(int count) {
                count++;
                this.count = count;
            }

            void tickWithoutSubscription(ServerTickEvent.Post event, Path path) throws Exception {
                Files.readString(path);
            }

            void read(Path path, Iterable<String> inputs) throws Exception {
                count = 0;
                var pattern = Pattern.compile("x");
                CODEC.parse(OPS, "outside a loop");
                for (String input : inputs) { pattern.matcher(input).matches(); }
                try (var list = Files.list(path);
                     var walk = Files.walk(path);
                     var directory = Files.newDirectoryStream(path)) {
                    list.count();
                    walk.count();
                    directory.iterator();
                }
                var encoder = new Deflater();
                var decoder = new Inflater();
                try { encoder.finish(); } finally {
                    encoder.end();
                    decoder.end();
                }
            }
            void plainBytes() {
                var noCompression = new ByteArrayOutputStream();
                noCompression.write(1);
            }
            void compressedBytes() throws Exception {
                var bytes = new ByteArrayOutputStream(1024);
                try (var zip = new GZIPOutputStream(bytes)) { zip.write(1); }
            }
        }
    ''',
    'src/share/java/example/SafeStore.java': '''
        package example;
        import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
        import java.nio.file.Files;
        import java.nio.file.LinkOption;
        import java.nio.file.Path;
        import java.nio.file.attribute.BasicFileAttributes;
        class SafeStore {
            void read(Path path) throws Exception {
                Files.isRegularFile(path, NOFOLLOW_LINKS);
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
                Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
                try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) { input.read(); }
            }
        }
    ''',
    'src/main/java/example/AtFileLimit.java': '\n'.join([
        'class AtFileLimit {',
        *(f'    int field{i};' for i in range(598)),
        '}',
    ]),
    'src/test/java/example/Ignored.java': '@SuppressWarnings("all") class Ignored {}',
}


class JavaLintTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.expected = []

    def fixture(self, path, text, *, suppress=False):
        lines = []
        for line in textwrap.dedent(text).strip('\n').splitlines():
            code, marker, names = line.partition(' // !')
            if marker:
                rules = names.split(',')
                if suppress:
                    rule, = rules
                    directive = f'// lint-ok: {rule} intentional exceptional case'
                    if rule in PRECEDING:
                        lines.append(' ' * (len(code) - len(code.lstrip())) + directive)
                    else:
                        code += ' ' + directive
                else:
                    self.expected.extend((path, len(lines) + 1, rule) for rule in rules)
            lines.append(code)
        self.write_file(path, '\n'.join(lines) + '\n')

    def write_file(self, path, text):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding='utf-8')

    def run_linter(self, status):
        result = subprocess.run(
            [sys.executable, str(LINTER), str(self.root)],
            capture_output=True, text=True, timeout=30,
        )
        output = result.stdout + result.stderr
        self.assertEqual(result.returncode, status, output)
        actual = []
        messages = []
        for line in output.splitlines():
            match = DIAGNOSTIC.fullmatch(line)
            if match:
                file, number, rule, message = match.groups()
                path = Path(file)
                if path.is_absolute():
                    path = path.relative_to(self.root)
                actual.append((path.as_posix(), int(number), rule))
                messages.append(message)
        self.assertCountEqual(actual, self.expected, output)
        return messages

    def test_reports_each_violation_at_its_anchor_and_rejects_malformed_directives(self):
        for path, source in VIOLATIONS.items():
            self.fixture(path, source)
        self.fixture('src/main/java/example/Directives.java', '''
            class Directives {
                volatile int count;
                void update() {
                    count++; // lint-ok: // !non-atomic-volatile,broad-suppress
                    // lint-ok // !broad-suppress
                    count++; // !non-atomic-volatile
                    count++; // lint-ok: not-a-lint-rule reason supplied // !non-atomic-volatile,broad-suppress
                    count++; // lint-ok: non-atomic-volatile // !non-atomic-volatile,broad-suppress
                    count++; // lint-ok: loop-heavy-parse wrong rule // !non-atomic-volatile
                    // lint-ok: non-atomic-volatile not immediately adjacent

                    count++; // !non-atomic-volatile
                }
            }
        ''')
        config = 'src/main/resources/example.mixins.json'
        self.write_file(config, json.dumps({
            'package': 'example',
            'mixins': ['HotMixin', 'GhostMixin'],
            'server': ['HotMixin'],
            'comment': '// lint-ok: mixin-json-bijection JSON cannot suppress a registration',
        }))
        self.expected.extend([(config, 1, 'mixin-json-bijection')] * 2)
        messages = self.run_linter(1)
        for expected in (
            'missing registration for example.OmittedMixin',
            'stale registration for example.GhostMixin',
            'duplicate registration for example.HotMixin',
        ):
            with self.subTest(message=expected):
                self.assertIn(expected, messages)

    def test_rechecks_same_size_edits_and_manifest_only_changes(self):
        source = 'src/main/java/example/CacheMixin.java'
        manifest = 'src/main/resources/example.mixins.json'
        text = 'package example; @Mixin(Target.class) class CacheMixin { volatile int n; void f() { n=1; } }'
        self.write_file(source, text)
        self.write_file(manifest, '{"package":"example","mixins":["CacheMixin"]}')
        self.run_linter(0)
        self.write_file(source, text.replace('n=1', 'n++'))
        self.expected.append((source, 1, 'non-atomic-volatile'))
        self.run_linter(1)
        self.write_file(manifest, '{"package":"example","mixins":[]}')
        self.expected.append((source, 1, 'mixin-json-bijection'))
        self.run_linter(1)

    def test_accepts_clean_code_and_exact_named_suppressions(self):
        for path, source in CLEAN.items():
            self.fixture(path, source)
        for path, source in VIOLATIONS.items():
            self.fixture(path, source, suppress=True)
        self.write_file('src/main/resources/example.mixins.json', json.dumps({
            'package': 'example', 'client': ['HotMixin'],
        }))
        self.write_file('src/share/resources/share.mixins.json', json.dumps({
            'package': 'example', 'server': ['SafeMixin'],
        }))
        self.write_file('src/test/resources/ignored.mixins.json', json.dumps({
            'package': 'example', 'mixins': ['NotAProductionMixin'],
        }))
        self.run_linter(0)

    def test_plugin_mixin_config_allows_dynamic_mixins_but_still_catches_stale_entries(self):
        self.write_file('src/main/java/example/DynamicMixin.java', 'package example; @Mixin(Target.class) class DynamicMixin {}')
        manifest = 'src/main/resources/example.mixins.json'
        self.write_file(manifest, json.dumps({
            'package': 'example', 'plugin': 'example.Plugin', 'mixins': [],
        }))
        self.run_linter(0)
        self.write_file(manifest, json.dumps({
            'package': 'example', 'plugin': 'example.Plugin', 'mixins': ['GhostMixin'],
        }))
        self.expected.append((manifest, 1, 'mixin-json-bijection'))
        self.run_linter(1)


if __name__ == '__main__':
    unittest.main()
