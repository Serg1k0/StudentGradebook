package ru.gradebook;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toSet;

/** Сохраняет список студентов из текста или CSV в одной транзакции SQLite. */
final class StudentImporter {
    private static final String GENERATED_ID_PREFIX = "local:";
    private final Database database;

    /** Использует подключение приложения к SQLite. */
    StudentImporter(Database database) {
        this.database = database;
    }

    /** Определяет правила чтения списка студентов. */
    enum Format { TEXT, CSV }

    /** Определяет, указывает ли преподаватель разделитель CSV вручную. */
    enum Delimiter {
        AUTO(null), SEMICOLON(csvPattern(';')), COMMA(csvPattern(','));

        private final Pattern pattern;

        /** Хранит шаблон строк для указанного разделителя. */
        Delimiter(Pattern pattern) {
            this.pattern = pattern;
        }
    }

    /** Содержит прочитанный текст и формат выбранного файла. */
    record FileContents(String text, Format format) {}

    /** Содержит число добавленных записей, обновлённых номеров, повторов и ошибки строк. */
    record Result(int added, int updated, int duplicates, List<String> errors) {}

    /** Хранит разделитель и число колонок CSV, определённые по первой читаемой строке. */
    private record CsvLayout(Pattern delimiter, int columns) {}

    /** Содержит ФИО, группу и введённый номер зачётной книжки, если он указан. */
    private record StudentInput(String number, String name, String group) {
        /** Возвращает ФИО и группу для сопоставления с записью без номера. */
        StudentIdentity identity() {
            return new StudentIdentity(name, group);
        }
    }

    /** Содержит ФИО и группу, по которым ищется запись без номера. */
    private record StudentIdentity(String name, String group) {}

    /** Сохраняет номер строки для сообщений при импорте. */
    private record ImportRow(int line, StudentInput student) {}

    /** Различает изменение данных, повтор и неоднозначное уточнение номера. */
    private enum Change { ADDED, UPDATED, DUPLICATE, AMBIGUOUS }

    /** Читает TXT или CSV для предварительного просмотра в окне импорта. */
    static FileContents readFile(Path file) throws IOException {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        Format format;
        if (name.endsWith(".csv")) {
            format = Format.CSV;
        } else if (name.endsWith(".txt")) {
            format = Format.TEXT;
        } else {
            throw new IllegalArgumentException("Выберите файл TXT или CSV.");
        }
        String text = withoutBom(Files.readString(file, StandardCharsets.UTF_8));
        if (text.isBlank()) {
            throw new IllegalArgumentException("Файл со списком студентов пуст.");
        }
        return new FileContents(text, format);
    }

    /** Импортирует ФИО или вставленные колонки с номерами зачёток в выбранную группу. */
    Result importList(String group, String text) throws SQLException {
        return importList(group, text, Format.TEXT);
    }

    /** Импортирует текст или CSV с автоматически определяемым разделителем. */
    Result importList(String group, String text, Format format) throws SQLException {
        return importList(group, text, format, Delimiter.AUTO);
    }

    /** Импортирует строки с выбранным разделителем и группой из формы. */
    Result importList(String group, String text, Format format, Delimiter delimiter) throws SQLException {
        String groupName = group.strip();
        String input = withoutBom(text);
        if (input.isBlank() || (format == Format.TEXT && groupName.isBlank())) {
            throw new IllegalArgumentException("Укажите группу и введите список студентов.");
        }
        List<String> lines = input.lines().toList();
        CsvLayout csv = format == Format.CSV ? csvLayout(lines, delimiter) : null;
        Map<Integer, String> errors = new TreeMap<>();
        List<ImportRow> rows = parseRows(groupName, lines, csv, errors);
        return database.transaction(() -> saveRows(rows, errors));
    }

    /** Разбирает строки, сохраняя исходные номера для сообщений об ошибках. */
    private static List<ImportRow> parseRows(String group, List<String> lines, CsvLayout csv,
            Map<Integer, String> errors) {
        List<ImportRow> rows = new ArrayList<>();
        boolean first = true;
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (line.isBlank()) {
                continue;
            }
            List<String> fields = csv == null ? List.of(line.split("\t", -1)) : csvFields(csv.delimiter(), line);
            boolean header = first && csv != null && fields.size() == csv.columns() && isHeader(fields);
            first = false;
            if (header) {
                continue;
            }
            int lineNumber = index + 1;
            if (csv != null && fields.size() != csv.columns()) {
                errors.put(lineNumber, "Строка " + lineNumber + " не совпадает с форматом колонок CSV.");
                continue;
            }
            try {
                rows.add(new ImportRow(lineNumber, parse(group, fields, csv != null)));
            } catch (IllegalArgumentException invalid) {
                errors.put(lineNumber, "Строка " + lineNumber + " " + invalid.getMessage());
            }
        }
        return rows;
    }

    /** Сохраняет студентов и учитывает конфликтующие номера в одном списке. */
    private Result saveRows(List<ImportRow> rows, Map<Integer, String> errors) throws SQLException {
        Map<StudentIdentity, Set<String>> numbers = rows.stream().map(ImportRow::student)
            .filter(student -> !student.number().isEmpty())
            .collect(groupingBy(StudentInput::identity, mapping(StudentInput::number, toSet())));
        int added = 0;
        int updated = 0;
        int duplicates = 0;
        for (ImportRow row : rows) {
            boolean singleNumber = numbers.getOrDefault(row.student().identity(), Set.of()).size() == 1;
            switch (saveStudent(row.student(), singleNumber)) {
                case ADDED -> added++;
                case UPDATED -> updated++;
                case DUPLICATE -> duplicates++;
                case AMBIGUOUS -> errors.put(row.line(),
                    "Строка " + row.line() + " содержит неоднозначное уточнение номера зачётки для этих ФИО и группы.");
            }
        }
        return new Result(added, updated, duplicates, List.copyOf(errors.values()));
    }

    /** Дополняет единственную совпавшую запись без номера либо сохраняет нового студента. */
    private Change saveStudent(StudentInput student, boolean singleNumber) throws SQLException {
        if (!student.number().isEmpty()) {
            if (!database.query("SELECT 1 FROM students WHERE id = ?", row -> row.getInt(1), student.number()).isEmpty()) {
                return Change.DUPLICATE;
            }
            List<String> matching = database.query("SELECT id FROM students WHERE grp = ? AND name = ?",
                row -> row.getString(1), student.group(), student.name());
            var withoutNumber = matching.stream().filter(StudentImporter::isInternalId).findFirst();
            if (withoutNumber.isPresent()) {
                if (matching.size() != 1 || !singleNumber) {
                    return Change.AMBIGUOUS;
                }
                assignNumber(withoutNumber.get(), student.number());
                return Change.UPDATED;
            }
        }
        return insertStudent(student) ? Change.ADDED : Change.DUPLICATE;
    }

    /** Меняет ключ студента вместе со ссылками на него в обоих журналах. */
    private void assignNumber(String currentId, String number) throws SQLException {
        database.update("PRAGMA defer_foreign_keys = ON");
        int updated = database.update("UPDATE students SET id = ? WHERE id = ?", number, currentId);
        if (updated != 1) {
            throw new SQLException("Не удалось уточнить номер зачётной книжки.");
        }
        database.update("UPDATE attendance SET student = ? WHERE student = ?", number, currentId);
        database.update("UPDATE defenses SET student = ? WHERE student = ?", number, currentId);
    }

    /** Проверяет поля и подставляет группу из формы, если она отсутствует в строке. */
    private static StudentInput parse(String defaultGroup, List<String> fields, boolean csv) {
        if (fields.isEmpty() || fields.size() > (csv ? 3 : 2)) {
            throw new IllegalArgumentException(csv ? "должна содержать ФИО либо колонки номера, ФИО и группы."
                : "должна содержать ФИО или две колонки: номер зачётки и ФИО.");
        }
        String number = fields.size() > 1 ? fields.get(0).strip() : "";
        String name = fields.get(fields.size() == 1 ? 0 : 1).replaceAll("(?U)\\s+", " ").strip();
        String group = fields.size() == 3 && !fields.get(2).isBlank() ? fields.get(2).strip() : defaultGroup;
        if (name.isBlank() || isInternalId(number)) {
            throw new IllegalArgumentException("должна содержать ФИО и корректный номер зачётки, если он указан.");
        }
        if (group.isBlank()) {
            throw new IllegalArgumentException("требует указать группу в списке или в форме импорта.");
        }
        return new StudentInput(number, name, group);
    }

    /** Добавляет студента и при необходимости группу. Повторный номер или ФИО без номера пропускается. */
    private boolean insertStudent(StudentInput student) throws SQLException {
        boolean noNumber = student.number().isEmpty();
        String id = noNumber ? GENERATED_ID_PREFIX + UUID.randomUUID() : student.number();
        database.update("""
            INSERT INTO groups(name)
            SELECT ? WHERE NOT EXISTS (SELECT 1 FROM students WHERE id = ?)
            ON CONFLICT(name) DO NOTHING
            """, student.group(), id);
        return database.update("""
            INSERT INTO students(id, name, grp)
            SELECT ?, ?, ?
            WHERE ? = 0 OR NOT EXISTS (SELECT 1 FROM students WHERE grp = ? AND name = ?)
            ON CONFLICT(id) DO NOTHING
            """, id, student.name(), student.group(), noNumber ? 1 : 0, student.group(), student.name()) == 1;
    }

    /** Создаёт шаблон для одной, двух или трёх колонок CSV, включая кавычки. */
    private static Pattern csvPattern(char separator) {
        String field = "(?:[ \t]*+\"((?:[^\"]|\"\")*+)\"[ \t]*+|([^\"" + separator + "]*+))";
        return Pattern.compile(field + "(?:" + separator + field + "(?:" + separator + field + ")?)?");
    }

    /** Проверяет, нужен ли явный выбор разделителя, прежде чем сохранять список. */
    static boolean requiresDelimiter(String text) {
        return detectDelimiter(withoutBom(text).lines().toList()) == Delimiter.AUTO;
    }

    /** Определяет число колонок первой строки, подходящей под выбранный разделитель. */
    private static CsvLayout csvLayout(List<String> lines, Delimiter choice) {
        Delimiter delimiter = choice == Delimiter.AUTO ? detectDelimiter(lines) : choice;
        if (delimiter == Delimiter.AUTO) {
            throw new IllegalArgumentException("В CSV есть запятые и точки с запятой. Укажите разделитель колонок.");
        }
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            List<String> fields = csvFields(delimiter.pattern, line);
            if (!fields.isEmpty()) {
                return new CsvLayout(delimiter.pattern, fields.size());
            }
        }
        return new CsvLayout(delimiter.pattern, 1);
    }

    /** Использует заголовок либо учитывает разделители вне кавычек по всему файлу. */
    private static Delimiter detectDelimiter(List<String> lines) {
        String first = lines.stream().filter(line -> !line.isBlank()).findFirst().orElse("");
        if (isHeader(csvFields(Delimiter.SEMICOLON.pattern, first))) {
            return Delimiter.SEMICOLON;
        }
        if (isHeader(csvFields(Delimiter.COMMA.pattern, first))) {
            return Delimiter.COMMA;
        }
        boolean semicolon = lines.stream().anyMatch(line -> hasUnquotedSeparator(line, ';'));
        boolean comma = lines.stream().anyMatch(line -> hasUnquotedSeparator(line, ','));
        if (semicolon && comma) {
            return Delimiter.AUTO;
        }
        return semicolon ? Delimiter.SEMICOLON : Delimiter.COMMA;
    }

    /** Отличает разделитель колонок от знака внутри поля в кавычках. */
    private static boolean hasUnquotedSeparator(String line, char separator) {
        boolean quoted = false;
        for (int index = 0; index < line.length(); index++) {
            char current = line.charAt(index);
            if (current == '"') {
                quoted = !quoted;
            } else if (!quoted && current == separator) {
                return true;
            }
        }
        return false;
    }

    /** Разбирает поля одной строки CSV и разворачивает двойные кавычки. */
    private static List<String> csvFields(Pattern pattern, String line) {
        Matcher match = pattern.matcher(line);
        if (!match.matches()) {
            return List.of();
        }
        List<String> fields = new ArrayList<>(3);
        for (int index = 1; index <= match.groupCount(); index += 2) {
            String quoted = match.group(index);
            String plain = match.group(index + 1);
            if (quoted != null) {
                fields.add(quoted.replace("\"\"", "\""));
            } else if (plain != null) {
                fields.add(plain);
            }
        }
        return fields;
    }

    /** Распознаёт заголовки колонок на английском и русском. */
    private static boolean isHeader(List<String> fields) {
        List<String> columns = fields.stream().map(value -> value.strip().toLowerCase(Locale.ROOT)).toList();
        Set<String> names = Set.of("full_name", "фио");
        return switch (columns.size()) {
            case 1 -> names.contains(columns.get(0));
            case 2, 3 -> Set.of("student_id", "номер зачётки", "номер зачетки").contains(columns.get(0))
                && names.contains(columns.get(1))
                && (columns.size() == 2 || Set.of("group", "группа").contains(columns.get(2)));
            default -> false;
        };
    }

    /** Убирает начальный маркер BOM, который встречается в файлах UTF-8 из Excel. */
    private static String withoutBom(String text) {
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    /** Возвращает номер зачётной книжки или прочерк для записи с внутренним идентификатором. */
    static String recordNumber(String id) {
        return isInternalId(id) ? "—" : id;
    }

    /** Проверяет признак записи, для которой номер зачётной книжки неизвестен. */
    private static boolean isInternalId(String id) {
        return id.startsWith(GENERATED_ID_PREFIX);
    }
}
