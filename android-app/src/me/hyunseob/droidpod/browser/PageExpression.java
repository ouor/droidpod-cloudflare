package me.hyunseob.droidpod.browser;

/** Finds the end of a page expression and whether its wrapper needs to allow await. */
record PageExpression(String source, boolean waits) {
    static PageExpression parse(String source) {
        int end = 0;
        boolean waits = false, operand = true, property = false;
        // A closing brace resumes template text only if it ends a substitution.
        // Use a stack rather than recursion for deeply nested page scripts.
        boolean[] substitution = new boolean[source.length()];
        int braces = 0;
        for (int i = 0; i < source.length(); ) {
            int start = i;
            char c = source.charAt(i++);
            char next = i < source.length() ? source.charAt(i) : 0;
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\ufeff') continue;
            if (c == '/' && next == '/') {
                while (i < source.length() && "\r\n\u2028\u2029".indexOf(source.charAt(i)) < 0) i++;
                continue;
            }
            if (c == '/' && next == '*') {
                int close = source.indexOf("*/", i + 1);
                if (close < 0) return new PageExpression(source, waits); // Let V8 report it.
                i = close + 2;
                continue;
            }
            boolean resume = c == '}' && braces > 0 && substitution[--braces];
            if (c == '`' || resume) {
                operand = false;
                while (i < source.length()) {
                    char ch = source.charAt(i++);
                    if (ch == '\\' && i < source.length()) i++;
                    else if (ch == '`') break;
                    else if (ch == '$' && i < source.length() && source.charAt(i) == '{') {
                        i++;
                        substitution[braces++] = true;
                        operand = true;
                        break;
                    }
                }
            } else if (c == '\'' || c == '"' || c == '/' && operand) {
                boolean inClass = false;
                while (i < source.length()) {
                    char ch = source.charAt(i++);
                    if (ch == '\\' && i < source.length()) i++;
                    else if (c == '/' && ch == '[') inClass = true;
                    else if (c == '/' && ch == ']') inClass = false;
                    else if (ch == c && !inClass) break;
                }
                if (c == '/') while (i < source.length() && Character.isLetter(source.charAt(i))) i++;
                operand = false;
            } else if (Character.isJavaIdentifierPart(c)) {
                while (i < source.length() && Character.isJavaIdentifierPart(source.charAt(i))) i++;
                String word = source.substring(start, i);
                if (!property && word.equals("await")) waits = true;
                operand = !property && switch (word) {
                    case "await", "return", "throw", "case", "yield", "typeof", "void", "delete",
                            "in", "instanceof", "new", "of" -> true;
                    default -> false;
                };
            } else if (c == '.' && source.startsWith("...", start)) {
                i += 2;
                operand = true;
            } else if ((c == '+' || c == '-') && next == c) {
                i++; // Prefix still needs an operand. Postfix still has one.
            } else {
                if (c == '{') substitution[braces++] = false;
                operand = c != ')' && c != ']' && c != '}' && c != '.';
            }
            property = c == '.' && !operand;
            if (c != ';') end = i;
        }
        return new PageExpression(source.substring(0, end), waits);
    }
}
