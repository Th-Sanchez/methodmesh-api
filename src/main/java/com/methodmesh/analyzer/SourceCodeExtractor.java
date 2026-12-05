package com.methodmesh.analyzer;

import com.github.javaparser.Range;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import java.util.ArrayList;
import java.util.List;

public final class SourceCodeExtractor {

    private SourceCodeExtractor() {
    }

    public record ExtractedCode(
            int startLine,
            int endLine,
            int commonIndent,
            String sourceCode
    ) {
    }

    public record RelativeLocation(
            int relativeLine,
            int startColumn,
            int endColumn
    ) {
    }

    public static ExtractedCode extract(CallableDeclaration<?> callable, List<String> fileLines) {
        Range range = callable.getRange()
                .orElseThrow(() -> new IllegalStateException("Callable has no source range: " + callable.getNameAsString()));

        int startLine = range.begin.line;
        for (AnnotationExpr annotation : callable.getAnnotations()) {
            if (annotation.getRange().isPresent()) {
                startLine = Math.min(startLine, annotation.getRange().get().begin.line);
            }
        }
        int endLine = range.end.line;

        int safeStart = Math.max(1, startLine);
        int safeEnd = Math.min(fileLines.size(), Math.max(safeStart, endLine));

        List<String> slice = new ArrayList<>(safeEnd - safeStart + 1);
        int minIndent = Integer.MAX_VALUE;

        for (int lineNum = safeStart; lineNum <= safeEnd; lineNum++) {
            String line = fileLines.get(lineNum - 1);
            slice.add(line);
            if (!line.isBlank()) {
                int indent = countLeadingWhitespace(line);
                if (indent < minIndent) {
                    minIndent = indent;
                }
            }
        }

        int commonIndent = (minIndent == Integer.MAX_VALUE) ? 0 : minIndent;
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < slice.size(); i++) {
            String line = slice.get(i);
            if (i > 0) {
                code.append('\n');
            }
            if (!line.isBlank() && line.length() >= commonIndent) {
                code.append(line.substring(commonIndent));
            } else if (!line.isBlank()) {
                code.append(line.stripLeading());
            }
        }

        return new ExtractedCode(safeStart, safeEnd, commonIndent, code.toString());
    }

    public static RelativeLocation toRelativeLocation(Range tokenRange, ExtractedCode extracted) {
        int relativeLine = Math.max(1, tokenRange.begin.line - extracted.startLine() + 1);
        int startColumn = Math.max(1, tokenRange.begin.column - extracted.commonIndent());
        int endColumn;
        if (tokenRange.end.line == tokenRange.begin.line) {
            endColumn = Math.max(startColumn, tokenRange.end.column - extracted.commonIndent());
        } else {
            endColumn = startColumn;
        }
        return new RelativeLocation(relativeLine, startColumn, endColumn);
    }

    private static int countLeadingWhitespace(String line) {
        int i = 0;
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        return i;
    }
}
