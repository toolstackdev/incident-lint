package dev.toolstack.incidentlint;

import com.github.javaparser.ast.CompilationUnit;
import java.nio.file.Path;
import java.util.List;

/** A check that looks at one parsed Java file. */
public interface Rule {
    String id();

    List<Finding> check(CompilationUnit unit, Path file);
}
