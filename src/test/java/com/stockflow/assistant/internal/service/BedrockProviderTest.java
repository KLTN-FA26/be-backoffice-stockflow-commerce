package com.stockflow.assistant.internal.service;

import com.anthropic.bedrock.backends.BedrockMantleBackend;
import com.anthropic.models.messages.MessageCreateParams;
import com.stockflow.assistant.internal.domain.LanguageModel;
import com.stockflow.assistant.internal.domain.Turn;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Claude on Amazon Bedrock ({@link ModelProvider#BEDROCK}), without a network: the provider's rules, the model id
 * Bedrock knows, no server-side fallback (Bedrock has none), and the backend built from the configured key and URL.
 */
class BedrockProviderTest {

    private static final String MANTLE = "https://bedrock-mantle.ap-southeast-1.api.aws/anthropic";

    private static AssistantProperties bedrock(String apiKey, String model, String baseUrl) {
        return new AssistantProperties(true, apiKey, model, "low", 6, 16000, 50, 90, Duration.ofSeconds(90),
                Duration.ofMinutes(15), true, baseUrl, "bedrock");
    }

    @Test
    void bedrockIsAProviderThatNeedsNoKeyOfItsOwnAndRefusesAnotherVendorsKey() {
        assertThat(ModelProvider.named("Bedrock")).isEqualTo(ModelProvider.BEDROCK);
        assertThat(ModelProvider.ids()).contains("bedrock");
        // The AWS credential chain (an IAM key, a profile, an instance role) is enough: no key here.
        assertThat(ModelProvider.BEDROCK.needsKey()).isFalse();
        assertThat(ModelProvider.BEDROCK.keyOfAnotherVendor("sk-ant-" + "api03-x")).isTrue();
        assertThat(ModelProvider.BEDROCK.keyOfAnotherVendor("AIza" + "Sy-x")).isTrue();
        assertThat(ModelProvider.BEDROCK.keyOfAnotherVendor("ABSK" + "bedrock-api-key")).isFalse();
    }

    @Test
    void aSwitchedOnBedrockAssistantWithNoKeyIsUsableOnTheAwsCredentialChain() {
        AssistantProperties properties = bedrock("", "claude-opus-5-5", MANTLE);

        assertThat(properties.providerKind()).isEqualTo(ModelProvider.BEDROCK);
        assertThat(properties.usable()).isTrue();
        assertThat(properties.endpoint()).isEqualTo(MANTLE);
        // An Anthropic key set by mistake is never sent to AWS.
        assertThat(bedrock("sk-ant-" + "api03-x", "claude-opus-5-5", MANTLE).usable()).isFalse();
    }

    @Test
    void theEndpointFollowsTheRegion() {
        assertThat(AssistantProperties.bedrockEndpoint("us-east-1"))
                .isEqualTo("https://bedrock-mantle.us-east-1.api.aws/anthropic");
        assertThat(AssistantProperties.bedrockEndpoint(" ")).isEqualTo("https://bedrock-mantle.api.aws/anthropic");
    }

    @Test
    void bedrockAsksForClaudeUnderItsAnthropicPrefix() {
        assertThat(ClaudeLanguageModel.wireModel(bedrock("", "claude-opus-5-5", MANTLE)))
                .isEqualTo("anthropic.claude-opus-5-5");
        assertThat(ClaudeLanguageModel.wireModel(bedrock("", "anthropic.claude-sonnet-5-5", MANTLE)))
                .isEqualTo("anthropic.claude-sonnet-5-5");
        assertThat(ClaudeLanguageModel.wireModel(bedrock("", "global.anthropic.claude-fable-5-2", MANTLE)))
                .isEqualTo("global.anthropic.claude-fable-5-2");
        AssistantProperties anthropic = new AssistantProperties(true, "sk-ant-" + "test", "claude-opus-5-5", "low",
                6, 16000, 50, 90, Duration.ofSeconds(90), Duration.ofMinutes(15), true, "", "anthropic");
        assertThat(ClaudeLanguageModel.wireModel(anthropic)).isEqualTo("claude-opus-5-5");
    }

    @Test
    void bedrockIsNotSentTheServerSideFallbackItDoesNotHave() {
        LanguageModel.Request request = new LanguageModel.Request("system", List.of(),
                List.of(new Turn.Question("Còn bao nhiêu?", "ctx")));
        AssistantProperties anthropic = new AssistantProperties(true, "sk-ant-" + "test", "claude-opus-5-5", "low",
                6, 16000, 50, 90, Duration.ofSeconds(90), Duration.ofMinutes(15), true, "", "anthropic");

        MessageCreateParams onBedrock = new ClaudeLanguageModel(null, bedrock("", "claude-opus-5-5", MANTLE))
                .params(request);
        MessageCreateParams onAnthropic = new ClaudeLanguageModel(null, anthropic).params(request);

        assertThat(onBedrock._additionalBodyProperties()).doesNotContainKey("fallbacks");
        assertThat(onBedrock._headers().values("anthropic-beta")).isEmpty();
        assertThat(onBedrock.model().asString()).isEqualTo("anthropic.claude-opus-5-5");
        assertThat(onAnthropic._additionalBodyProperties()).containsKey("fallbacks");
    }

    @Test
    void theBackendTakesTheConfiguredKeyAndUrl() {
        BedrockMantleBackend backend = AssistantModelConfig.bedrock(bedrock("ABSK" + "test-key", "claude-opus-5-5",
                MANTLE));

        assertThat(backend.baseUrl()).isEqualTo(MANTLE);
        assertThat(backend.apiKey()).contains("ABSK" + "test-key");
    }
}
