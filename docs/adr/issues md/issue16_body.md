**Goal**: Add Spring AI LLM explanation for REVIEW decisions, with timeout fallback and schema validation.

## What You'll Learn
- Spring AI integration (Ollama local, OpenAI-compatible)
- Structured output with JSON Schema validation
- Async processing with timeout/fallback
- Prompt engineering for consistent output

## Tasks

### 1. Dependencies (fraud-service/pom.xml)
```xml
<!-- Spring AI -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-openai</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-ollama</artifactId>
</dependency>

<!-- JSON Schema Validation -->
<dependency>
    <groupId>com.networknt</groupId>
    <artifactId>json-schema-validator</artifactId>
    <version>1.5.0</version>
</dependency>
```

### 2. LLM Explanation Schema
```java
// Structured output - matches JSON Schema
public record LlmFraudExplanation(
    @JsonProperty("riskLevel") String riskLevel,           // LOW, MEDIUM, HIGH
    @JsonProperty("reasons") List<String> reasons,         // Human-readable reasons
    @JsonProperty("suggestedAction") String suggestedAction, // APPROVE, REJECT, ESCALATE
    @JsonProperty("confidence") double confidence          // 0.0 - 1.0
) {
    // Validation
    public boolean isValid() {
        return List.of("LOW", "MEDIUM", "HIGH").contains(riskLevel) &&
               List.of("APPROVE", "REJECT", "ESCALATE").contains(suggestedAction) &&
               confidence >= 0.0 && confidence <= 1.0 &&
               reasons != null && !reasons.isEmpty();
    }
}
```

### 3. JSON Schema for Validation
```json
{
  "$schema": "http://json-schema.org/draft-07/schema#",
  "type": "object",
  "properties": {
    "riskLevel": { "type": "string", "enum": ["LOW", "MEDIUM", "HIGH"] },
    "reasons": { "type": "array", "items": { "type": "string" }, "minItems": 1 },
    "suggestedAction": { "type": "string", "enum": ["APPROVE", "REJECT", "ESCALATE"] },
    "confidence": { "type": "number", "minimum": 0.0, "maximum": 1.0 }
  },
  "required": ["riskLevel", "reasons", "suggestedAction", "confidence"],
  "additionalProperties": false
}
```

### 4. Spring AI Configuration
```java
@Configuration
public class LlmConfig {
    
    @Value("${fraud.llm.provider:ollama}")
    private String provider;
    
    @Value("${spring.ai.ollama.base-url:http://localhost:11434}")
    private String ollamaUrl;
    
    @Value("${spring.ai.ollama.chat.model:llama3.1}")
    private String ollamaModel;
    
    @Value("${spring.ai.openai.api-key:}")
    private String openaiKey;
    
    @Value("${spring.ai.openai.chat.model:gpt-4o-mini}")
    private String openaiModel;
    
    @Bean
    public ChatClient chatClient() {
        if ("ollama".equals(provider)) {
            var options = OllamaChatOptions.builder()
                .model(ollamaModel)
                .temperature(0.1)  // Low temp for consistency
                .build();
            return OllamaChatClient.builder()
                .baseUrl(ollamaUrl)
                .defaultOptions(options)
                .build();
        } else {
            var options = OpenAiChatOptions.builder()
                .model(openaiModel)
                .temperature(0.1)
                .build();
            return OpenAiChatClient.builder()
                .apiKey(openaiKey)
                .defaultOptions(options)
                .build();
        }
    }
}
```

### 5. LLM Explainer Service
```java
@Service
@RequiredArgsConstructor
public class FraudLlmExplainer {
    
    private final ChatClient chatClient;
    private final JsonSchemaValidator schemaValidator;
    private final ObjectMapper objectMapper;
    
    @Value("${fraud.llm.timeout-ms:5000}")
    private long timeoutMs;
    
    // Called async for REVIEW decisions only
    public Optional<LlmFraudExplanation> generateExplanation(CheckFraudCommand cmd, List<String> ruleReasons) {
        String prompt = buildPrompt(cmd, ruleReasons);
        
        try {
            // Call with timeout
            String response = chatClient.prompt()
                .user(prompt)
                .call()
                .content();
            
            // Parse and validate
            LlmFraudExplanation explanation = parseAndValidate(response);
            
            if (explanation != null && explanation.isValid()) {
                return Optional.of(explanation);
            }
            
            log.warn("LLM returned invalid explanation: {}", response);
            return Optional.empty();
            
        } catch (Exception e) {
            log.warn("LLM explanation failed: {}", e.getMessage());
            return Optional.empty();
        }
    }
    
    private String buildPrompt(CheckFraudCommand cmd, List<String> ruleReasons) {
        return """
            You are a fraud analyst. Analyze this order and provide a structured explanation.
            
            Order Details:
            - Order ID: %s
            - Customer ID: %s
            - Amount: $%.2f
            - Shipping Address: %s
            - Billing Address: %s
            - Email: %s
            
            Rule-Based Risk Factors (already detected):
            %s
            
            Provide your analysis in this EXACT JSON format:
            {
              "riskLevel": "LOW|MEDIUM|HIGH",
              "reasons": ["reason 1", "reason 2", ...],
              "suggestedAction": "APPROVE|REJECT|ESCALATE",
              "confidence": 0.0-1.0
            }
            
            Guidelines:
            - LOW risk = likely legitimate, suggest APPROVE
            - MEDIUM risk = uncertain, suggest ESCALATE for human review
            - HIGH risk = likely fraud, suggest REJECT
            - Confidence: how sure you are (0.0-1.0)
            - Reasons: specific, actionable observations
            """.formatted(
                cmd.orderId(),
                cmd.customerId(),
                cmd.amount(),
                cmd.shippingAddress(),
                cmd.billingAddress(),
                cmd.email(),
                ruleReasons.stream().map(r -> "- " + r).collect(Collectors.joining("\n"))
            );
    }
    
    private LlmFraudExplanation parseAndValidate(String json) {
        try {
            // Clean up markdown code blocks if present
            String cleanJson = json.replaceAll("```json|```", "").trim();
            
            // Validate against schema
            JsonNode jsonNode = objectMapper.readTree(cleanJson);
            Set<ValidationMessage> errors = schemaValidator.validateSchema(llmSchemaJsonNode, jsonNode);
            if (!errors.isEmpty()) {
                log.warn("Schema validation failed: {}", errors);
                return null;
            }
            
            return objectMapper.readValue(cleanJson, LlmFraudExplanation.class);
            
        } catch (Exception e) {
            log.warn("Failed to parse LLM response: {}", e.getMessage());
            return null;
        }
    }
}
```

### 6. Async with Timeout (CompletableFuture)
```java
@Service
@RequiredArgsConstructor
public class FraudLlmExplainer {
    
    // ... config ...
    
    public CompletableFuture<Optional<LlmFraudExplanation>> generateExplanationAsync(
            CheckFraudCommand cmd, List<String> ruleReasons) {
        
        return CompletableFuture.supplyAsync(() -> {
            try {
                return generateExplanation(cmd, ruleReasons).orElse(null);
            } catch (Exception e) {
                log.warn("LLM async failed: {}", e.getMessage());
                return null;
            }
        }).orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
          .exceptionally(ex -> {
              log.warn("LLM timeout after {}ms: {}", timeoutMs, ex.getMessage());
              return null;
          });
    }
}
```

### 7. Integration in Fraud Service
```java
// In FraudService.checkFraud() - after saving REVIEW decision
if (result.decision() == FraudDecision.REVIEW) {
    llmExplainer.generateExplanationAsync(cmd, result.triggeredRules())
        .thenAccept(explanationOpt -> {
            explanationOpt.ifPresent(explanation -> {
                // Update fraud_check with LLM explanation
                fraudCheckRepository.findById(cmd.orderId()).ifPresent(check -> {
                    check.setLlmExplanation(objectMapper.writeValueAsString(explanation));
                    fraudCheckRepository.save(check);
                });
            });
        });
}
```

### 8. Configuration (application.properties)
```properties
# LLM Provider: ollama or openai
fraud.llm.provider=ollama
fraud.llm.timeout-ms=5000

# Ollama (local)
spring.ai.ollama.base-url=http://localhost:11434
spring.ai.ollama.chat.model=llama3.1

# OpenAI (cloud)
spring.ai.openai.api-key=${OPENAI_API_KEY:}
spring.ai.openai.chat.model=gpt-4o-mini
```

### 9. Eval Set (50 Synthetic Orders)
```java
// fraud-eval/src/main/java/com/shop24/fraudeval/FraudEvaluator.java
@Component
public class FraudEvaluator {
    
    private final FraudRuleEngine ruleEngine;
    private final FraudLlmExplainer llmExplainer;
    
    public void runEvaluation() {
        List<EvalCase> cases = loadEvalCases();  // 50 cases from JSON
        
        int agreements = 0;
        int total = cases.size();
        
        for (EvalCase tc : cases) {
            var cmd = tc.toCommand();
            
            // Rule decision
            FraudResult ruleResult = ruleEngine.checkFraud(cmd);
            
            // LLM explanation (only for REVIEW)
            LlmFraudExplanation llmResult = null;
            if (ruleResult.decision() == FraudDecision.REVIEW) {
                llmResult = llmExplainer.generateExplanation(cmd, ruleResult.triggeredRules()).orElse(null);
            }
            
            // Compare
            boolean agrees = false;
            if (llmResult != null) {
                agrees = tc.expectedRiskLevel().equalsIgnoreCase(llmResult.riskLevel()) &&
                         tc.expectedAction().equalsIgnoreCase(llmResult.suggestedAction());
            } else {
                // No LLM result = fallback to rules
                agrees = tc.expectedRiskLevel().equalsIgnoreCase(ruleResult.riskLevel());
            }
            
            if (agrees) agreements++;
        }
        
        double agreementRate = (double) agreements / total * 100;
        
        // Generate report
        generateReport(agreementRate, total, agreements);
    }
}
```

### 10. Eval Cases JSON (`fraud-eval/src/main/resources/eval-cases.json`)
```json
[
  {
    "orderId": "eval-1",
    "customerId": "cust-established",
    "amount": 50.00,
    "shippingAddress": "123 Main St",
    "billingAddress": "123 Main St",
    "email": "user@gmail.com",
    "expectedRiskLevel": "LOW",
    "expectedAction": "APPROVE"
  },
  {
    "orderId": "eval-2",
    "customerId": "cust-new",
    "amount": 2000.00,
    "shippingAddress": "123 Main St",
    "billingAddress": "456 Other St",
    "email": "user@tempmail.com",
    "expectedRiskLevel": "HIGH",
    "expectedAction": "REJECT"
  }
  // ... 48 more cases
]
```

## Java 21 Features to Practice
- **Records** for structured output
- **Pattern Matching** not heavily used
- **Stream API** for prompt building
- **CompletableFuture** for async with timeout
- **Virtual Threads**: LLM calls are I/O bound

## Acceptance Criteria
- [ ] Spring AI configured for Ollama (local) and OpenAI (cloud)
- [ ] Structured prompt with JSON Schema validation
- [ ] Async generation with 5s timeout
- [ ] Fallback: if LLM fails/times out, order still goes to review with rule reasons only
- [ ] LLM explanation saved to fraud_checks.llm_explanation
- [ ] Provider switchable via config
- [ ] 50 eval cases covering approve/reject/review scenarios
- [ ] Evaluation script reports agreement percentage
- [ ] Agreement % documented in README