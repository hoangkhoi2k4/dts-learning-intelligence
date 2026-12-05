package com.dts.dts_learning_intelligence.knowledge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Manifest;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeReleaseService.ReleaseImport;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeReleaseService.ReviewReceipt;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Local console entry point. It does not register a web route. */
@Component
@Profile("local")
@ConditionalOnProperty(name = "dts.knowledge.command")
public class LocalKnowledgeCatalogCommand implements ApplicationRunner {
    private final KnowledgeReleaseService service;
    private final Environment env;
    private final ObjectMapper json = new ObjectMapper();

    public LocalKnowledgeCatalogCommand(KnowledgeReleaseService service, Environment env) {
        this.service = service;
        this.env = env;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        String command = env.getRequiredProperty("dts.knowledge.command");
        switch (command) {
            case "validate", "validate-proposal" -> {
                var draft = read("draft", ReleaseImport.class);
                var manifest = read("manifest", Manifest.class);
                var errors = command.equals("validate-proposal")
                        ? service.validateProposal(draft, manifest) : service.validate(draft, manifest);
                if (!errors.isEmpty()) {
                    throw new IllegalArgumentException(String.join(", ", errors));
                }
                System.out.println("KNOWLEDGE_VALIDATED");
            }
            case "import", "stage", "review" -> {
                Path receipt = file("receipt");
                if (Files.exists(receipt)) {
                    throw new IllegalArgumentException("Receipt output already exists");
                }
                var draft = read("draft", ReleaseImport.class);
                var manifest = read("manifest", Manifest.class);
                var result = switch (command) {
                    case "stage" -> service.stageDraft(draft, manifest, actor());
                    case "review" -> service.reviewStagedDraft(read("staged-receipt", ReviewReceipt.class),
                            draft, manifest, actor());
                    default -> service.importDraft(draft, manifest, actor());
                };
                String serialized = json.writeValueAsString(result);
                // Preserve the committed receipt in console output if writing the destination fails.
                System.out.println(serialized);
                Files.writeString(receipt, serialized, java.nio.file.StandardOpenOption.CREATE_NEW);
            }
            case "approve" -> service.approve(read("receipt", ReviewReceipt.class), actor());
            case "publish" -> service.publish(read("receipt", ReviewReceipt.class), actor());
            case "retire" -> service.retire(read("receipt", ReviewReceipt.class));
            default -> throw new IllegalArgumentException("Unknown knowledge command");
        }
    }

    private UUID actor() {
        return UUID.fromString(env.getRequiredProperty("dts.knowledge.operator-id"));
    }

    private Path file(String name) {
        return Path.of(env.getRequiredProperty("dts.knowledge." + name));
    }

    private <T> T read(String name, Class<T> type) throws IOException {
        return json.readValue(file(name).toFile(), type);
    }
}
