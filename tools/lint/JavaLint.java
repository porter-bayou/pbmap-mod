import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import javax.lang.model.element.Modifier;
import javax.tools.ToolProvider;

/** Parse only: neither loads the project's classes nor runs annotation processors. */
public final class JavaLint extends TreePathScanner<Void, Void> {
    private static final Set<String> RULES = Set.of("mixin-return-inject", "mixin-hot-handler-size", "mixin-hot-alloc",
            "tick-thread-blocking-io", "loop-heavy-parse", "unclosed-resource", "unbounded-access-cache",
            "non-atomic-volatile", "default-baos-deflater", "storage-symlink-safety", "mixin-json-bijection",
            "file-line-cap", "broad-suppress");
    private static final Pattern ESCAPE = Pattern.compile("lint-ok: +([a-z-]+) +(.+)");
    private static final Set<String> HANDLERS = Set.of("Inject", "WrapOperation", "WrapMethod", "ModifyReturnValue", "Redirect");
    private static final Set<String> FILE_CHECKS = Set.of("isRegularFile", "isDirectory", "readAttributes", "newInputStream");
    private final CompilationUnitTree unit;
    private final SourcePositions positions;
    private final Path file;
    private final boolean command, store;
    private final BitSet code = new BitSet();
    private final Map<Integer, Set<String>> escapes = new HashMap<>();
    private final Map<String, String> staticImports = new HashMap<>();
    private final Deque<Map<String, String>> scopes = new ArrayDeque<>();
    private Set<String> volatiles = Set.of();
    private Map<String, String> fields;
    private String className;
    private boolean mixin, hot, tick;
    private int loops;
    private Compression compression;

    private static final class Compression {
        final List<Tree> buffers = new ArrayList<>();
        boolean compresses;
    }

    public static void main(String[] args) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("JavaLint requires a JDK");
        try (var files = compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
            var diagnostics = new javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>();
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromStrings(Arrays.asList(args)));
            var positions = Trees.instance(task).getSourcePositions();
            var units = task.parse();
            if (!diagnostics.getDiagnostics().isEmpty()) {
                diagnostics.getDiagnostics().forEach(System.err::println);
                if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == javax.tools.Diagnostic.Kind.ERROR))
                    System.exit(1);
            }
            for (var unit : units) new JavaLint(unit, positions).scan(unit, null);
        }
    }

    private JavaLint(CompilationUnitTree unit, SourcePositions positions) throws IOException {
        this.unit = unit;
        this.positions = positions;
        file = Path.of(unit.getSourceFile().toUri());
        String name = file.getFileName().toString();
        command = name.endsWith("Command.java") || name.endsWith("Commands.java");
        store = name.endsWith("Store.java");
        for (ImportTree imp : unit.getImports()) {
            if (imp.isStatic() && imp.getQualifiedIdentifier() instanceof MemberSelectTree member)
                staticImports.put(member.getIdentifier().toString(), simple(member.getExpression()));
        }
        String source = unit.getSourceFile().getCharContent(true).toString();
        int lines = markLines(source);
        if (lines > 600) report(1, "file-line-cap", lines + " lines; split files over 600 lines");
    }

    private int line(Tree t) { return (int) unit.getLineMap().getLineNumber(positions.getStartPosition(unit, t)); }

    private void report(Tree t, String rule, String message) { report(line(t), rule, message); }

    private void report(int line, String rule, String message) {
        if (!escapes.getOrDefault(line, Set.of()).contains(rule))
            System.out.println("D\t" + file + "\t" + line + "\t" + rule + "\t" + message);
    }

    private void directive(String comment, int line) {
        if (!comment.startsWith("lint-ok")) return;
        var match = ESCAPE.matcher(comment);
        if (!match.matches() || !RULES.contains(match.group(1)) || match.group(2).isBlank()) {
            System.out.println("D\t" + file + "\t" + line + "\tbroad-suppress\tuse // lint-ok: <exact-rule-id> <reason>");
            return;
        }
        int target = code.get(line) ? line : line + 1;
        String rule = match.group(1);
        if (rule.equals("file-line-cap") && line == 1) target = 1;
        escapes.computeIfAbsent(target, ignored -> new HashSet<>()).add(rule);
        if (rule.equals("mixin-json-bijection")) System.out.println("S\t" + file + "\t" + target);
    }

    /** Javac's public trees omit comments. Count physical code lines without treating literal contents as directives. */
    private int markLines(String text) {
        int line = 1;
        boolean block = false, multiline = false;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                if (c == '\r' && text.startsWith("\n", i + 1)) i++;
                line++;
            } else if (block) {
                if (text.startsWith("*/", i)) { block = false; i++; }
            } else if (multiline || quote != 0) {
                if (!Character.isWhitespace(c)) code.set(line);
                if (c == '\\' && i + 1 < text.length() && "\r\n".indexOf(text.charAt(i + 1)) < 0) i++;
                else if (multiline && text.startsWith("\"\"\"", i)) { multiline = false; i += 2; }
                else if (c == quote) quote = 0;
            } else if (text.startsWith("/*", i)) {
                block = true;
                i++;
            } else if (text.startsWith("//", i)) {
                int start = i + 2;
                i = start;
                while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') i++;
                directive(text.substring(start, i).strip(), line);
                i--;
            } else if (!Character.isWhitespace(c)) {
                code.set(line);
                if (text.startsWith("\"\"\"", i)) { multiline = true; i += 2; }
                else if (c == '\'' || c == '"') quote = c;
            }
        }
        return text.isEmpty() || text.endsWith("\n") || text.endsWith("\r") ? line - 1 : line;
    }

    private static String simple(Tree tree) {
        return switch (tree) {
            case IdentifierTree id -> id.getName().toString();
            case MemberSelectTree member -> member.getIdentifier().toString();
            case ParameterizedTypeTree type -> simple(type.getType());
            case ParenthesizedTree parens -> simple(parens.getExpression());
            case MethodInvocationTree call -> simple(call.getMethodSelect());
            case null, default -> "";
        };
    }

    private static AnnotationTree annotation(ModifiersTree modifiers, String name) {
        for (var a : modifiers.getAnnotations()) if (simple(a.getAnnotationType()).equals(name)) return a;
        return null;
    }

    private static Tree argument(AnnotationTree annotation, String key) {
        for (var arg : annotation.getArguments()) {
            if (arg instanceof AssignmentTree assign) {
                if (simple(assign.getVariable()).equals(key)) return assign.getExpression();
            } else if (key.equals("value")) return arg;
        }
        return null;
    }

    private static boolean literal(Tree t, Object value) {
        if (t instanceof NewArrayTree a && a.getInitializers() != null)
            return a.getInitializers().stream().anyMatch(e -> literal(e, value));
        return t instanceof LiteralTree l && value.equals(l.getValue());
    }

    private static boolean atReturn(Tree t) {
        if (t instanceof NewArrayTree a && a.getInitializers() != null)
            return a.getInitializers().stream().anyMatch(JavaLint::atReturn);
        return t instanceof AnnotationTree a && simple(a.getAnnotationType()).equals("At") && literal(argument(a, "value"), "RETURN");
    }

    @Override public Void visitAnnotation(AnnotationTree a, Void unused) {
        if (simple(a.getAnnotationType()).equals("SuppressWarnings") && literal(argument(a, "value"), "all"))
            report(a, "broad-suppress", "name the specific warning instead of all");
        return super.visitAnnotation(a, unused);
    }

    @Override public Void visitClass(ClassTree type, Void unused) {
        var previousFields = fields;
        String previousName = className;
        var previousVolatiles = volatiles;
        boolean previousMixin = mixin, previousHot = hot, previousTick = tick;
        int previousLoops = loops;
        var previousCompression = compression;
        hot = tick = false;
        loops = 0;
        compression = null;
        mixin = annotation(type.getModifiers(), "Mixin") != null;
        if (mixin && getCurrentPath().getParentPath().getLeaf() == unit) {
            String pkg = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
            System.out.println("M\t" + file + "\t" + line(type) + "\t" + pkg + type.getSimpleName());
        }
        volatiles = new HashSet<>();
        className = type.getSimpleName().toString();
        fields = new HashMap<>();
        scopes.push(fields);
        for (Tree member : type.getMembers()) if (member instanceof VariableTree v) {
            declare(v);
            if (v.getModifiers().getFlags().contains(Modifier.VOLATILE)) volatiles.add(v.getName().toString());
        }
        super.visitClass(type, unused);
        scopes.pop();
        fields = previousFields;
        className = previousName;
        volatiles = previousVolatiles;
        mixin = previousMixin;
        hot = previousHot;
        tick = previousTick;
        loops = previousLoops;
        compression = previousCompression;
        return null;
    }

    private static boolean event(MethodTree method) {
        if (annotation(method.getModifiers(), "SubscribeEvent") == null) return false;
        for (var param : method.getParameters()) {
            String type = param.getType().toString();
            for (String part : type.split("\\."))
                if (part.equals("ServerTickEvent") || part.startsWith("Player") && part.endsWith("Event")) return true;
        }
        return false;
    }

    @Override public Void visitMethod(MethodTree method, Void unused) {
        var mods = method.getModifiers();
        if (mixin && method.getBody() != null) {
            for (var a : mods.getAnnotations()) {
                String kind = simple(a.getAnnotationType());
                if (!HANDLERS.contains(kind)) continue;
                if (kind.equals("Inject") && literal(argument(a, "cancellable"), true) && atReturn(argument(a, "at")))
                    report(method, "mixin-return-inject", "use MixinExtras @ModifyReturnValue");
                hot = !kind.equals("Redirect");
                int start = line(method.getBody());
                int end = (int) unit.getLineMap().getLineNumber(positions.getEndPosition(unit, method.getBody()) - 1);
                if (end > start && code.get(start + 1, end).cardinality() > 18)
                    report(method, "mixin-hot-handler-size", "move the active path to a @Unique helper; keep the idle guard small");
                break;
            }
        }
        tick = command || event(method);
        compression = new Compression();
        scopes.push(new HashMap<>());
        super.visitMethod(method, unused);
        if (compression.compresses) for (Tree buffer : compression.buffers)
            report(buffer, "default-baos-deflater", "pre-size the compressed output buffer");
        scopes.pop();
        compression = null;
        tick = hot = false;
        return null;
    }

    private void declare(VariableTree v) {
        String type = simple(v.getType());
        if (type.isEmpty() && v.getInitializer() instanceof NewClassTree init) type = simple(init.getIdentifier());
        if (type.isEmpty() && v.getInitializer() instanceof LiteralTree l && l.getValue() instanceof String) type = "String";
        if (type.isEmpty() && v.getInitializer() instanceof MethodInvocationTree call) type = receiver(call);
        scopes.peek().put(v.getName().toString(), type);
    }

    @Override public Void visitVariable(VariableTree v, Void unused) {
        if (!scopes.isEmpty()) declare(v);
        return super.visitVariable(v, unused);
    }

    @Override public Void scan(Tree tree, Void unused) {
        if (tree == null) return null;
        boolean loop = switch (tree.getKind()) {
            case FOR_LOOP, ENHANCED_FOR_LOOP, WHILE_LOOP, DO_WHILE_LOOP -> true;
            default -> false;
        };
        boolean lambda = tree instanceof LambdaExpressionTree;
        boolean scope = loop || lambda || tree instanceof BlockTree || tree instanceof CatchTree || tree instanceof TryTree;
        if (scope) scopes.push(new HashMap<>());
        int previous = loops;
        boolean previousHot = hot, previousTick = tick;
        if (loop) loops++;
        if (lambda) { hot = tick = false; loops = 0; }
        super.scan(tree, unused);
        if (scope) scopes.pop();
        loops = previous;
        hot = previousHot;
        tick = previousTick;
        return null;
    }

    private String receiver(Tree t) {
        if (t instanceof LiteralTree l && l.getValue() instanceof String) return "String";
        if (t instanceof NewClassTree init) return simple(init.getIdentifier());
        if (t instanceof MethodInvocationTree call && call.getMethodSelect() instanceof MemberSelectTree method) {
            if (method.getIdentifier().contentEquals("build") && method.getExpression() instanceof MethodInvocationTree builder
                    && receiver(builder).equals("HttpClient.Builder")) return "HttpClient";
            if (method.getIdentifier().contentEquals("newBuilder") && simple(method.getExpression()).equals("HttpClient"))
                return "HttpClient.Builder";
            if (method.getIdentifier().contentEquals("newHttpClient") && simple(method.getExpression()).equals("HttpClient"))
                return "HttpClient";
            if (method.getIdentifier().contentEquals("toString")) return "String";
        }
        String name = simple(t);
        for (var scope : scopes) if (scope.containsKey(name)) return scope.get(name);
        return name;
    }

    private boolean resourceHeader() {
        for (TreePath p = getCurrentPath(); p.getParentPath() != null; p = p.getParentPath()) {
            Tree parent = p.getParentPath().getLeaf();
            if (parent instanceof TryTree t) return t.getResources().contains(p.getLeaf());
            if (parent instanceof BlockTree || parent instanceof LambdaExpressionTree || parent instanceof ClassTree) break;
        }
        return false;
    }

    private void allocation(Tree t) {
        report(t, "mixin-hot-alloc", "allocate in a @Unique helper after the idle guard");
    }

    @Override public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
        var select = call.getMethodSelect();
        String name = simple(select);
        Tree target = select instanceof MemberSelectTree m ? m.getExpression() : null;
        String owner = target == null ? staticImports.getOrDefault(name, "") : receiver(target);
        boolean files = owner.equals("Files");
        boolean regex = owner.equals("Pattern") && name.equals("compile");
        if (hot && (regex || target != null && name.equals("stream") && call.getArguments().isEmpty()
                || owner.equals("String") && name.equals("format")))
            allocation(call);
        boolean join = target != null && name.equals("join") && (call.getArguments().isEmpty() || owner.equals("Thread"));
        if (tick && (files || join || owner.equals("Thread") && name.equals("sleep") || owner.equals("HttpClient") && name.equals("send")))
            report(call, "tick-thread-blocking-io", "move blocking work off the server thread");
        if (loops > 0 && (regex || simple(target).equals("CODEC") && name.equals("parse") || owner.equals("String") && name.equals("matches")))
            report(call, "loop-heavy-parse", "hoist parsing or cache the result outside the loop");
        if (files && (name.equals("list") || name.equals("walk") || name.equals("newDirectoryStream")) && !resourceHeader())
            report(call, "unclosed-resource", "open the directory stream in try-with-resources");
        if (store && files && FILE_CHECKS.contains(name) && call.getArguments().stream().noneMatch(a -> simple(a).equals("NOFOLLOW_LINKS")))
            report(call, "storage-symlink-safety", "pass LinkOption.NOFOLLOW_LINKS");
        return super.visitMethodInvocation(call, unused);
    }

    private boolean ended() {
        TreePath declaration = getCurrentPath().getParentPath();
        String variable;
        if (declaration.getLeaf() instanceof VariableTree v) {
            variable = v.getName().toString();
        } else if (declaration.getLeaf() instanceof AssignmentTree a) {
            variable = a.getVariable().toString();
            declaration = declaration.getParentPath();
        } else return false;
        if (!(declaration.getParentPath().getLeaf() instanceof BlockTree block)) return false;
        var statements = block.getStatements();
        for (int i = statements.indexOf(declaration.getLeaf()) + 1; i < statements.size(); i++) {
            if (!(statements.get(i) instanceof TryTree t) || t.getFinallyBlock() == null) continue;
            for (var statement : t.getFinallyBlock().getStatements()) {
                if (statement instanceof ExpressionStatementTree e && e.getExpression() instanceof MethodInvocationTree call
                        && call.getMethodSelect() instanceof MemberSelectTree member && member.getIdentifier().contentEquals("end")
                        && member.getExpression().toString().equals(variable) && call.getArguments().isEmpty()) return true;
            }
        }
        return false;
    }

    @Override public Void visitNewClass(NewClassTree creation, Void unused) {
        if (hot) allocation(creation);
        String name = simple(creation.getIdentifier());
        var args = creation.getArguments();
        if (name.equals("LinkedHashMap") && args.size() == 3 && literal(args.get(2), true)) {
            var body = creation.getClassBody();
            if (body == null || body.getMembers().stream().noneMatch(m -> m instanceof MethodTree method
                    && method.getName().contentEquals("removeEldestEntry") && method.getParameters().size() == 1))
                report(creation, "unbounded-access-cache", "bound the access-order cache with removeEldestEntry");
        }
        if (compression != null) {
            if ((name.equals("Deflater") || name.equals("Inflater")) && !ended())
                report(creation, "unclosed-resource", "call end() on this " + name + " in finally");
            if (name.equals("ByteArrayOutputStream") && args.isEmpty()) compression.buffers.add(creation);
            if (name.equals("DeflaterOutputStream") || name.equals("GZIPOutputStream")) compression.compresses = true;
        }
        return super.visitNewClass(creation, unused);
    }

    @Override public Void visitNewArray(NewArrayTree array, Void unused) {
        if (hot && array.getType() != null) allocation(array);
        return super.visitNewArray(array, unused);
    }

    private void mutation(Tree operation, ExpressionTree variable) {
        String name = simple(variable);
        if (!volatiles.contains(name)) return;
        while (variable instanceof ParenthesizedTree p) variable = p.getExpression();
        if (variable instanceof MemberSelectTree member) {
            String owner = simple(member.getExpression());
            if (!owner.equals("this") && !owner.equals(className)) return;
        } else {
            for (var scope : scopes) {
                if (scope.containsKey(name)) {
                    if (scope != fields) return;
                    break;
                }
            }
        }
        report(operation, "non-atomic-volatile", "volatile does not make a read-modify-write atomic");
    }

    @Override public Void visitUnary(UnaryTree op, Void unused) {
        switch (op.getKind()) {
            case POSTFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_INCREMENT, PREFIX_DECREMENT -> mutation(op, op.getExpression());
            default -> { }
        }
        return super.visitUnary(op, unused);
    }

    @Override public Void visitCompoundAssignment(CompoundAssignmentTree op, Void unused) {
        switch (op.getKind()) {
            case PLUS_ASSIGNMENT, MINUS_ASSIGNMENT, MULTIPLY_ASSIGNMENT -> mutation(op, op.getVariable());
            default -> { }
        }
        return super.visitCompoundAssignment(op, unused);
    }
}
