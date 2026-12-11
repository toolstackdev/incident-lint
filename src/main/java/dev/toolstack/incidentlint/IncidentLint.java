package dev.toolstack.incidentlint;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import dev.toolstack.incidentlint.rules.CacheStampedeRule;
import dev.toolstack.incidentlint.rules.CheckThenActRule;
import dev.toolstack.incidentlint.rules.TransactionalProxyRule;
import dev.toolstack.incidentlint.rules.VirtualThreadPinningRule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Incident Lint: catches the production bugs from Production Incident Room before they ship.
 *
 *   java -jar incident-lint.jar [path ...]      (default: current directory)
 *
 * Exit code 0 = clean, 1 = findings, 2 = usage or I/O error.
 */
public final class IncidentLint {

    public static final List<Rule> RULES = List.of(new TransactionalProxyRule(), new VirtualThreadPinningRule(),
            new CheckThenActRule(), new CacheStampedeRule());

    private final JavaParser parser = new JavaParser(
            new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21));

    public List<Finding> lintSource(String source, Path file) {
        ParseResult<CompilationUnit> result = parser.parse(source);
        if (result.getResult().isEmpty()) {
            return List.of();
        }
        List<Finding> out = new ArrayList<>();
        for (Rule rule : RULES) {
            out.addAll(rule.check(result.getResult().get(), file));
        }
        return out;
    }

    public List<Finding> lintPath(Path root) throws IOException {
        List<Finding> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().replace('\\', '/').contains("/target/"))
                    .sorted().toList()) {
                out.addAll(lintSource(Files.readString(f), f));
            }
        }
        out.sort(Comparator.comparing((Finding f) -> f.file().toString()).thenComparingInt(Finding::line));
        return out;
    }

    public static void main(String[] args) {
        List<Path> roots = args.length == 0 ? List.of(Path.of(".")) : Stream.of(args).map(Path::of).toList();
        IncidentLint lint = new IncidentLint();
        int total = 0;
        try {
            for (Path root : roots) {
                Path base = root.toAbsolutePath().normalize();
                for (Finding f : lint.lintPath(base)) {
                    System.out.println(f.format(Files.isDirectory(base) ? base : base.getParent()));
                    total++;
                }
            }
        } catch (IOException e) {
            System.err.println("incident-lint: " + e.getMessage());
            System.exit(2);
        }
        System.out.println(total == 0 ? "incident-lint: no incidents found" : "incident-lint: %d finding(s)".formatted(total));
        System.exit(total == 0 ? 0 : 1);
    }
}
