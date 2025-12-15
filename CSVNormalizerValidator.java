package CSV;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// ==========================================
// 1. CUSTOM EXCEPTIONS [cite: 452, 489]
// ==========================================

class SchemaMismatchException extends Exception {
    public SchemaMismatchException(String message) { super(message); }
}

class TypeConversionException extends RuntimeException {
    public TypeConversionException(String message) { super(message); }
}

// ==========================================
// 2. MODEL & SCHEMA
// ==========================================

// Represents a field definition from schema.json
record SchemaField(String name, String type, boolean required, String regex, String rangeMin, String rangeMax) {}

// Represents the status of a processed row
enum RowStatus { VALID, INVALID }

// ==========================================
// 3. ABSTRACTIONS & INTERFACES [cite: 449, 481]
// ==========================================

// [cite: 449] Abstract class for validation rules
abstract class ValidationRule {
    protected String fieldName;
    
    public ValidationRule(String fieldName) {
        this.fieldName = fieldName;
    }
    
    // Returns null if valid, error message if invalid
    public abstract String validate(String value);
}

// [cite: 449] Interface for Normalization
interface Normalizer {
    String normalize(String value);
}

// ==========================================
// 4. CONCRETE RULES & STRATEGIES [cite: 449]
// ==========================================

// [cite: 449] Concrete Rule: Required Field
class RequiredRule extends ValidationRule {
    public RequiredRule(String fieldName) { super(fieldName); }

    @Override
    public String validate(String value) {
        if (value == null || value.trim().isEmpty()) {
            return "Field '" + fieldName + "' is required but empty.";
        }
        return null;
    }
}

// [cite: 449] Concrete Rule: Regex Validation
class RegexRule extends ValidationRule {
    private final Pattern pattern;

    public RegexRule(String fieldName, String regex) {
        super(fieldName);
        this.pattern = Pattern.compile(regex);
    }

    @Override
    public String validate(String value) {
        if (value == null || value.isEmpty()) return null; // Skip if empty (handled by RequiredRule)
        if (!pattern.matcher(value).matches()) {
            return "Field '" + fieldName + "' format mismatch. Expected: " + pattern.pattern();
        }
        return null;
    }
}

// [cite: 449] Concrete Rule: Range Validation (Numeric)
class RangeRule extends ValidationRule {
    private final double min;
    private final double max;

    public RangeRule(String fieldName, String min, String max) {
        super(fieldName);
        this.min = Double.parseDouble(min);
        this.max = Double.parseDouble(max);
    }

    @Override
    public String validate(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            double val = Double.parseDouble(value);
            if (val < min || val > max) {
                return "Field '" + fieldName + "' value " + val + " out of range [" + min + ", " + max + "].";
            }
        } catch (NumberFormatException e) {
            return "Field '" + fieldName + "' must be numeric.";
        }
        return null;
    }
}

// ==========================================
// 5. FACTORY & NORMALIZER [cite: 450]
// ==========================================

class RuleFactory {
    // [cite: 450] Factory pattern to create rules based on schema
    public static List<ValidationRule> createRules(SchemaField field) {
        List<ValidationRule> rules = new ArrayList<>();
        
        if (field.required()) {
            rules.add(new RequiredRule(field.name()));
        }
        if (field.regex() != null && !field.regex().isEmpty()) {
            rules.add(new RegexRule(field.name(), field.regex()));
        }
        if (field.rangeMin() != null && !field.rangeMin().isEmpty()) {
            rules.add(new RangeRule(field.name(), field.rangeMin(), field.rangeMax()));
        }
        
        return rules;
    }
}

class BasicNormalizer implements Normalizer {
    // [cite: 446] Normalize types (trim, case)
    @Override
    public String normalize(String value) {
        if (value == null) return "";
        return value.trim(); 
        // Additional normalization (Date formatting, Uppercase) could be added here
    }
}

// ==========================================
// 6. BUILDER & STATS [cite: 450, 448]
// ==========================================

class StatsBuilder {
    private int totalRows = 0;
    private int validRows = 0;
    private int invalidRows = 0;
    private final Map<String, Integer> rejectionReasons = new HashMap<>();

    public void addResult(boolean isValid, List<String> errors) {
        totalRows++;
        if (isValid) {
            validRows++;
        } else {
            invalidRows++;
            for (String err : errors) {
                rejectionReasons.put(err, rejectionReasons.getOrDefault(err, 0) + 1);
            }
        }
    }

    public String buildReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Validation Statistics ===\n");
        sb.append("Total Rows Processed: ").append(totalRows).append("\n");
        sb.append("Valid Rows: ").append(validRows).append("\n");
        sb.append("Invalid Rows: ").append(invalidRows).append("\n");
        sb.append("Rejection Rate: ").append(totalRows > 0 ? (double)invalidRows/totalRows * 100 : 0).append("%\n"); // [cite: 448]
        sb.append("\nTop Rejection Reasons:\n");
        rejectionReasons.entrySet().stream()
            .sorted((a, b) -> b.getValue().compareTo(a.getValue()))
            .limit(5)
            .forEach(e -> sb.append("- ").append(e.getKey()).append(": ").append(e.getValue()).append("\n"));
        return sb.toString();
    }
    
    public String getCsvStats() {
        return "Total,Valid,Invalid,RejectionRate\n" + 
               totalRows + "," + validRows + "," + invalidRows + "," + (totalRows > 0 ? (double)invalidRows/totalRows : 0);
    }
}

// ==========================================
// 7. CORE SERVICE [cite: 444, 450]
// ==========================================

class ValidationService {
    private final List<SchemaField> schema;
    private final Map<String, List<ValidationRule>> fieldRules;
    private final Normalizer normalizer;
    private final StatsBuilder stats;

    public ValidationService(List<SchemaField> schema) {
        this.schema = schema;
        this.fieldRules = new HashMap<>();
        this.normalizer = new BasicNormalizer();
        this.stats = new StatsBuilder();

        // Initialize rules per field (Strategy / Factory)
        for (SchemaField field : schema) {
            fieldRules.put(field.name(), RuleFactory.createRules(field));
        }
    }

    // [cite: 450] Chain of Responsibility pipeline logic
    public void process(String inputFile, String cleanFile, String rejectsFile, String auditFile) throws IOException {
        try (BufferedReader br = Files.newBufferedReader(Paths.get(inputFile));
             BufferedWriter cleanWriter = Files.newBufferedWriter(Paths.get(cleanFile));
             BufferedWriter rejectWriter = Files.newBufferedWriter(Paths.get(rejectsFile));
             BufferedWriter auditWriter = Files.newBufferedWriter(Paths.get(auditFile))) {

            String headerLine = br.readLine();
            if (headerLine == null) return;

            // Write headers
            cleanWriter.write(headerLine + "\n");
            rejectWriter.write(headerLine + ",Error_Reason\n");

            String[] headers = headerLine.split(",");
            Map<Integer, String> indexToField = new HashMap<>();
            for (int i = 0; i < headers.length; i++) {
                indexToField.put(i, headers[i].trim());
            }

            String line;
            int rowNum = 1;
            
            // [cite: 444] Iterative row processing
            while ((line = br.readLine()) != null) {
                String[] values = line.split(",", -1); // -1 to keep empty trailing strings
                List<String> rowErrors = new ArrayList<>();
                List<String> cleanValues = new ArrayList<>();

                // [cite: 445] Per-field validation
                for (int i = 0; i < headers.length; i++) {
                    String fieldName = indexToField.get(i);
                    String rawValue = (i < values.length) ? values[i] : "";
                    
                    // [cite: 446] Normalize
                    String normalizedValue = normalizer.normalize(rawValue);
                    cleanValues.add(normalizedValue);

                    // Validate
                    if (fieldRules.containsKey(fieldName)) {
                        for (ValidationRule rule : fieldRules.get(fieldName)) {
                            String error = rule.validate(normalizedValue);
                            if (error != null) {
                                rowErrors.add(error);
                            }
                        }
                    }
                }

                // [cite: 447] Split good/bad rows
                if (rowErrors.isEmpty()) {
                    cleanWriter.write(String.join(",", cleanValues) + "\n");
                    stats.addResult(true, null);
                } else {
                    String reason = String.join(" | ", rowErrors);
                    rejectWriter.write(String.join(",", cleanValues) + ",\"" + reason + "\"\n");
                    auditWriter.write("Row " + rowNum + " Rejected: " + reason + "\n");
                    stats.addResult(false, rowErrors);
                }
                rowNum++;
            }
        }
    }
    
    public StatsBuilder getStats() { return stats; }
}

// ==========================================
// 8. IO UTIL (Manual JSON Parsing)
// ==========================================

class SchemaLoader {
    // Basic parser to avoid external dependencies for this standalone example.
    // In a real project, use Jackson/Gson.
    public static List<SchemaField> loadSchema(String jsonPath) throws IOException {
        List<SchemaField> fields = new ArrayList<>();
        String content = Files.readString(Paths.get(jsonPath));
        
        // Very basic regex to find objects in a JSON array
        Pattern objectPattern = Pattern.compile("\\{([^}]+)\\}");
        Matcher objectMatcher = objectPattern.matcher(content);

        while (objectMatcher.find()) {
            String obj = objectMatcher.group(1);
            Map<String, String> kv = new HashMap<>();
            
            // Extract Key-Values
            Pattern kvPattern = Pattern.compile("\"(.*?)\"\\s*:\\s*(\"[^\"]*\"|true|false|[0-9.]+)");
            Matcher kvMatcher = kvPattern.matcher(obj);
            while (kvMatcher.find()) {
                kv.put(kvMatcher.group(1), kvMatcher.group(2).replace("\"", ""));
            }

            fields.add(new SchemaField(
                kv.get("name"),
                kv.get("type"),
                Boolean.parseBoolean(kv.getOrDefault("required", "false")),
                kv.getOrDefault("regex", ""),
                kv.get("min"), // null if missing
                kv.get("max")  // null if missing
            ));
        }
        return fields;
    }
}

// ==========================================
// 9. MAIN APP (CLI) [cite: 440, 472]
// ==========================================

public class CSVNormalizerValidator {
    public static void main(String[] args) {
        // [cite: 472] CLI Interface
        Scanner scanner = new Scanner(System.in);
        System.out.println("=== Project 29: CSV Normalizer & Validator ===");
        
        try {
            System.out.println("Enter command (format: validate <raw_csv> <schema_json>):");
            System.out.print("> ");
            String input = scanner.nextLine();
            String[] parts = input.split(" ");

            if (parts.length < 3 || !parts[0].equalsIgnoreCase("validate")) {
                System.out.println("Invalid command. Usage: validate raw.csv schema.json");
                return;
            }

            String rawFile = parts[1];
            String schemaFile = parts[2];

            // [cite: 503] Validate inputs
            if (!Files.exists(Paths.get(rawFile)) || !Files.exists(Paths.get(schemaFile))) {
                System.err.println("Error: Input files do not exist.");
                return;
            }

            // Load Schema
            System.out.println("Loading schema...");
            List<SchemaField> schema = SchemaLoader.loadSchema(schemaFile);

            // Execute Service
            ValidationService service = new ValidationService(schema);
            System.out.println("Processing " + rawFile + "...");
            
            // [cite: 443] Outputs
            service.process(rawFile, "clean.csv", "rejects.csv", "audit.txt");

            // Write Stats
            StatsBuilder stats = service.getStats();
            Files.writeString(Paths.get("stats.csv"), stats.getCsvStats());
            
            System.out.println("Validation Complete.");
            System.out.println(stats.buildReport());
            System.out.println("Outputs generated: clean.csv, rejects.csv, audit.txt, stats.csv");

        } catch (Exception e) {
            e.printStackTrace(); // [cite: 502]
        }
    }
}