package com.xiaozhi.ai.llm.memory;

import com.xiaozhi.ai.llm.TokenEstimator;
import com.xiaozhi.ai.llm.factory.ChatModelFactory;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.MessageMetadataBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.model.bo.SummaryBO;
import com.xiaozhi.summary.convert.SummaryConvert;
import com.xiaozhi.utils.DateUtils;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.template.st.StTemplateRenderer;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Conversation 窗口改写、上下文估算、异步压缩/退避/边界与历史格式化、工厂和摘要器不变量 */
class ConversationTest {

    @Test
    void windowOperationsRespectIdentityToolChainAndOrphanPrefix() {
        UserMessage u1 = new UserMessage("今天天气怎么样");
        AssistantMessage call = toolCall("call-1", "getWeather");
        ToolResponseMessage resp = toolResponse("call-1", "getWeather");
        UserMessage u2 = new UserMessage("换一个");
        AssistantMessage a2 = new AssistantMessage("好的");

        Conversation conv = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .history(List.of(toolResponse("c0", "orphan"), new AssistantMessage("残余"), u1, call, resp, u2, a2))
                .build();
        assertThat(conv.rawMessages()).containsExactly(u1, call, resp, u2, a2);

        AssistantMessage late = new AssistantMessage("今天晴。");
        conv.insertAfterTurn(u1, List.of(late));
        assertThat(conv.rawMessages()).containsExactly(u1, call, resp, late, u2, a2);

        AssistantMessage truncated = new AssistantMessage("好");
        conv.replace(a2, truncated);
        conv.replace(new AssistantMessage("不存在"), new AssistantMessage("忽略"));
        conv.add(new SystemMessage("不进历史"));
        assertThat(conv.rawMessages()).containsExactly(u1, call, resp, late, u2, truncated);

        conv.remove(truncated);
        AssistantMessage appended = new AssistantMessage("追加");
        conv.insertAfterTurn(new UserMessage("不在历史里"), List.of(appended));
        assertThat(conv.rawMessages()).containsExactly(u1, call, resp, late, u2, appended);
    }

    /** 加载历史时剔除孤立的工具响应和未配对的 tool_calls（含 id 错配或无响应），完整工具链保留 */
    @Test
    void unpairedToolMessagesAreDroppedOnLoad() {
        UserMessage u1 = new UserMessage("今天天气");
        AssistantMessage call1 = toolCall("call-1", "getWeather");
        ToolResponseMessage resp1 = toolResponse("call-1", "getWeather");
        ToolResponseMessage wrongResp = toolResponse("call-x", "getWeather");
        AssistantMessage reply1 = new AssistantMessage("晴天");
        UserMessage u2 = new UserMessage("那明天呢");
        AssistantMessage reply2 = new AssistantMessage("多云");

        Conversation orphanResp = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .history(List.of(u1, resp1, reply1, u2, reply2))
                .build();
        assertThat(orphanResp.rawMessages()).containsExactly(u1, reply1, u2, reply2);

        Conversation unpairedCall = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .history(List.of(u1, call1, wrongResp, reply1, u2, call1, reply2))
                .build();
        assertThat(unpairedCall.rawMessages()).containsExactly(u1, reply1, u2, reply2);

        Conversation intact = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .history(List.of(u1, call1, resp1, reply1))
                .build();
        assertThat(intact.rawMessages()).containsExactly(u1, call1, resp1, reply1);
    }

    @Test
    void contextTokensTracksBaselineToolTurnReplacementAndOverhead() {
        Conversation conv = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").userId(1)
                .summary("用户喜欢篮球")
                .maxMessages(20).tokenBudget(100_000).promptOverhead(4000).keepMessages(8)
                .build();
        UserMessage u1 = new UserMessage("你好");
        AssistantMessage a1 = new AssistantMessage("你好呀");
        conv.add(u1);
        conv.add(a1);
        assertThat(conv.contextTokens())
                .isEqualTo(4000 + TokenEstimator.estimate("用户喜欢篮球") + TokenEstimator.estimate(List.of(u1, a1)));

        AssistantMessage full = replyWithUsage("讲个故事从前有座山", 2000);
        conv.add(new UserMessage("讲故事"));
        conv.add(full);
        assertThat(conv.contextTokens()).isEqualTo(2000 + TokenEstimator.estimate(full));

        AssistantMessage truncated = new AssistantMessage("从前有座山");
        conv.replace(full, truncated);
        assertThat(conv.contextTokens()).isEqualTo(2000 + TokenEstimator.estimate(truncated));

        int beforeTool = conv.contextTokens();
        UserMessage uTool = new UserMessage("查天气");
        AssistantMessage call = toolCall("c1", "getWeather");
        ToolResponseMessage resp = toolResponse("c1", "getWeather");
        AssistantMessage toolReply = replyWithUsage("今天晴", 4300);
        conv.add(uTool);
        conv.add(call);
        conv.add(resp);
        conv.add(toolReply);
        assertThat(conv.contextTokens())
                .isEqualTo(beforeTool + TokenEstimator.estimate(List.of(uTool, call, resp, toolReply)))
                .isLessThan(4300);

        AssistantMessage lower = replyWithUsage("再见", 1900);
        conv.add(new UserMessage("再见"));
        conv.add(lower);
        assertThat(conv.contextTokens()).isEqualTo(1900 + TokenEstimator.estimate(lower));
    }

    @Test
    void compactionRespectsIdentityToolChainsFlushConcurrencyAndDiscard() throws Exception {
        CountDownLatch batchDone = new CountDownLatch(1);
        List<List<Message>> batches = new CopyOnWriteArrayList<>();
        Summarizer summarizer = (prev, batch) -> {
            batches.add(List.copyOf(batch));
            batchDone.countDown();
            return "用户在闲聊";
        };
        Conversation conv = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .summarizer(summarizer).maxMessages(4).tokenBudget(100_000).promptOverhead(0).keepMessages(2)
                .build();

        UserMessage u1 = new UserMessage("嗯");
        AssistantMessage a1 = new AssistantMessage("我在");
        conv.add(u1);
        conv.add(a1);
        conv.add(new UserMessage("嗯"));
        AssistantMessage a2 = replyWithUsage("好的", 3000);
        conv.add(a2);

        assertThat(batchDone.await(5, TimeUnit.SECONDS)).isTrue();
        awaitZeroCompacting(conv);
        assertThat(batches.getFirst()).containsExactly(u1, a1);
        assertThat(conv.rawMessages()).extracting(Message::getText).containsExactly("嗯", "好的");
        assertThat(conv.contextTokens())
                .isEqualTo(3000 - TokenEstimator.estimate(List.of(u1, a1)) + TokenEstimator.estimate(a2));
        assertThat(conv.messages()).filteredOn(m -> m.getMessageType() == MessageType.SYSTEM)
                .extracting(Message::getText).anySatisfy(t -> assertThat(t).contains("用户在闲聊"));

        // 工具链不被拆断 & stale 构造触发 & flush 与运行中压缩排队
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(2);
        Summarizer gated = (prev, batch) -> {
            if (entered.getCount() > 0) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            secondDone.countDown();
            return "摘要";
        };
        Conversation flushing = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .summarizer(gated).maxMessages(16).tokenBudget(100_000).promptOverhead(0).keepMessages(2)
                .build();
        flushing.add(new UserMessage("第一问"));
        flushing.add(new AssistantMessage("第一答"));
        flushing.flush();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        flushing.add(new UserMessage("第二问"));
        flushing.add(new AssistantMessage("第二答"));
        flushing.flush();
        release.countDown();
        assertThat(secondDone.await(5, TimeUnit.SECONDS)).isTrue();
        awaitZeroCompacting(flushing);
        assertThat(flushing.rawMessages()).isEmpty();

        // 陈旧历史构造即压，discard 阻止后续压缩
        Instant twoHoursAgo = Instant.now().minus(Duration.ofHours(2));
        Summarizer staleSum = mock(Summarizer.class);
        when(staleSum.summarize(nullable(String.class), anyList())).thenReturn("旧摘要");
        List<Message> stale = List.of(
                at(new UserMessage("昨天聊到哪了"), twoHoursAgo),
                at(new AssistantMessage("聊到篮球"), twoHoursAgo));
        Conversation staleConv = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .history(stale).summarizer(staleSum).maxMessages(4).tokenBudget(100_000).promptOverhead(0).keepMessages(2)
                .build();
        verify(staleSum, timeout(5000)).summarize(null, stale);
        awaitZeroCompacting(staleConv);
        staleConv.discard();
        staleConv.add(new UserMessage("新问"));
        staleConv.add(new AssistantMessage("新答"));
        staleConv.flush();
        verify(staleSum, times(1)).summarize(nullable(String.class), anyList());
    }

    @Test
    void compactionFailureResetsFlagAndBackoffTrimsToHardCap() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch twoFailed = new CountDownLatch(2);
        Summarizer failing = (prev, batch) -> {
            int n = calls.incrementAndGet();
            twoFailed.countDown();
            if (n == 1) {
                throw new NoClassDefFoundError("missing");
            }
            throw new IllegalStateException("摘要不可用");
        };
        Conversation conv = Conversation.builder()
                .ownerId("dev-1").roleId(1).sessionId("s1").roleDesc("角色").userId(1)
                .summarizer(failing).maxMessages(2).tokenBudget(100_000).promptOverhead(0).keepMessages(0)
                .build();

        conv.add(new UserMessage("问0"));
        conv.add(new AssistantMessage("答0"));
        awaitUntil(() -> calls.get() == 1 && Boolean.FALSE.equals(ReflectionTestUtils.getField(conv, "compacting")));
        assertThat(conv.rawMessages()).hasSize(2);

        conv.add(new UserMessage("问1"));
        conv.add(new AssistantMessage("答1"));
        assertThat(twoFailed.await(5, TimeUnit.SECONDS)).isTrue();
        awaitZeroCompacting(conv);

        for (int i = 2; i < 12; i++) {
            conv.add(new UserMessage("问" + i));
            conv.add(new AssistantMessage("答" + i));
        }
        assertThat(conv.rawMessages()).hasSizeLessThanOrEqualTo(8)
                .extracting(Message::getText).endsWith("问11", "答11");
        assertThat(calls).hasValue(2);
    }

    @Test
    void formatterFactoryAndLlmSummarizerPreserveMetadataAndScope() {
        Map<String, Object> meta = new HashMap<>();
        meta.put(ChatMemory.TIME_MILLIS_KEY, Instant.parse("2026-09-19T02:00:00Z"));
        MessageMetadataBO bo = new MessageMetadataBO();
        bo.setEmotion("fearful");
        meta.put(MessageMetadataBO.METADATA_KEY, bo);
        String rendered = MessageHistoryFormatter.format(List.of(
                UserMessage.builder().text("我怕打雷").metadata(meta).build(),
                toolCall("1", "get_weather"),
                new AssistantMessage("陪着你")));
        assertThat(rendered).contains("[fearful] 我怕打雷", "ASSISTANT:[tool_call:get_weather]", "ASSISTANT:陪着你");

        ChatMemory memory = mock(ChatMemory.class);
        ChatModelFactory modelFactory = mock(ChatModelFactory.class);
        ChatModel model = mock(ChatModel.class);
        RoleBO role = new RoleBO();
        role.setRoleId(1);
        role.setRoleDesc("测试角色");
        when(modelFactory.getChatModel(role)).thenReturn(model);

        DefaultConversationFactory factory = new DefaultConversationFactory(memory, modelFactory);
        ReflectionTestUtils.setField(factory, "maxMessages", 16);
        ReflectionTestUtils.setField(factory, "keepMessages", 8);
        ReflectionTestUtils.setField(factory, "contextBudgetRatio", 0.7);
        ReflectionTestUtils.setField(factory, "defaultContextLength", 32768);
        ReflectionTestUtils.setField(factory, "promptOverhead", 4000);

        Instant until = Instant.parse("2026-09-14T08:00:00Z");
        when(memory.findLastSummaryBySession("s1"))
                .thenReturn(new SummaryBO().setSummary("聊篮球").setLastMessageTimestamp(DateUtils.toDateTime(until)));
        when(memory.findBySession("s1", until)).thenReturn(List.of(new UserMessage("继续"), new AssistantMessage("好")));
        Conversation webConv = factory.initSessionConversation("web:9", 9, role, "s1");
        assertThat(webConv.rawMessages()).extracting(Message::getText).containsExactly("继续", "好");
        verify(memory, never()).find(anyString(), anyInt(), anyInt());

        role.setModelId(5);
        when(modelFactory.resolveConfig(role)).thenReturn(new ConfigBO().setContextLength(131072), new ConfigBO());
        assertThat(factory.tokenBudget(role)).isEqualTo(91750);
        assertThat(factory.tokenBudget(role)).isEqualTo(22938);

        when(model.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("用户喜欢篮球")))))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("")))));
        PromptTemplate initTpl = PromptTemplate.builder()
                .renderer(StTemplateRenderer.builder().startDelimiterToken('$').endDelimiterToken('$').build())
                .template("首次摘要 $datetime$\n$conversation$").build();
        PromptTemplate contTpl = PromptTemplate.builder()
                .renderer(StTemplateRenderer.builder().startDelimiterToken('$').endDelimiterToken('$').build())
                .template("续写摘要 $last_summary$\n$conversation$").build();
        LlmSummarizer llmSummarizer = new LlmSummarizer(model, initTpl, contTpl, memory, "web:9", 1, "s1");

        Instant lastAt = Instant.parse("2026-09-14T08:00:00Z");
        AssistantMessage last = at(new AssistantMessage("好玩"), lastAt);
        assertThat(llmSummarizer.summarize(null, List.of(new UserMessage("喜欢篮球"), last))).isEqualTo("用户喜欢篮球");
        ArgumentCaptor<SummaryBO> saved = ArgumentCaptor.forClass(SummaryBO.class);
        verify(memory).save(saved.capture());
        assertThat(saved.getValue().getSessionId()).isEqualTo("s1");
        assertThat(saved.getValue().getLastMessageTimestamp()).isEqualTo(DateUtils.toDateTime(lastAt));

        assertThatThrownBy(() -> llmSummarizer.summarize(null, List.of(new UserMessage("空"), new AssistantMessage("回"))))
                .isInstanceOf(IllegalStateException.class);
        verify(memory, times(1)).save(any(SummaryBO.class));
    }

    /** 非东八区下 LlmSummarizer 写出的墙上时间经 SummaryConvert 往返后，续接工厂还原出的时刻与原消息一致 */
    @Test
    void summaryTimestampSurvivesRoundTripInNonShanghaiTimezone() {
        DateUtils.use(Clock.fixed(Instant.parse("2026-09-21T05:35:00Z"), ZoneId.of("America/Los_Angeles")));
        try {
            ChatMemory memory = mock(ChatMemory.class);
            ChatModelFactory modelFactory = mock(ChatModelFactory.class);
            ChatModel model = mock(ChatModel.class);
            SummaryConvert summaryConvert = Mappers.getMapper(SummaryConvert.class);

            Instant summarizedUntil = Instant.parse("2026-09-21T05:32:39.564Z");
            when(model.call(any(Prompt.class)))
                    .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("聊了篮球")))));
            AssistantMessage last = at(new AssistantMessage("篮球很好玩"), summarizedUntil);
            PromptTemplate tpl = new PromptTemplate("摘要");
            new LlmSummarizer(model, tpl, tpl, memory, "device-1", 1, null)
                    .summarize(null, List.of(new UserMessage("我喜欢篮球"), last));

            ArgumentCaptor<SummaryBO> saved = ArgumentCaptor.forClass(SummaryBO.class);
            verify(memory).save(saved.capture());
            SummaryBO stored = summaryConvert.toBO(summaryConvert.toDO(saved.getValue()));
            assertThat(summaryConvert.toResp(stored).getId())
                    .isEqualTo(Instant.parse("2026-09-21T05:35:00Z").toEpochMilli());
            when(memory.findLastSummary("device-1", 1)).thenReturn(stored);

            RoleBO role = new RoleBO();
            role.setRoleId(1);
            when(modelFactory.getChatModel(role)).thenReturn(model);
            DefaultConversationFactory factory = new DefaultConversationFactory(memory, modelFactory);
            ReflectionTestUtils.setField(factory, "maxMessages", 16);
            ReflectionTestUtils.setField(factory, "keepMessages", 8);
            ReflectionTestUtils.setField(factory, "contextBudgetRatio", 0.7);
            ReflectionTestUtils.setField(factory, "defaultContextLength", 32768);
            ReflectionTestUtils.setField(factory, "promptOverhead", 4000);
            factory.initConversation("device-1", 9, role, "session-1");

            verify(memory).find("device-1", 1, summarizedUntil);
        } finally {
            DateUtils.reset();
        }
    }

    private static AssistantMessage replyWithUsage(String text, int promptTokens) {
        return AssistantMessage.builder().content(text)
                .properties(Map.of(ChatMemory.USAGE_KEY, new DefaultUsage(promptTokens, 20))).build();
    }

    private static AssistantMessage toolCall(String callId, String name) {
        return AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", name, "{}"))).build();
    }

    private static ToolResponseMessage toolResponse(String callId, String name) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(callId, name, "晴"))).build();
    }

    private static <T extends Message> T at(T message, Instant instant) {
        MessageTimeMetadata.setTimeMillis(message, instant);
        return message;
    }

    private static void awaitZeroCompacting(Conversation conv) {
        awaitUntil(() -> Boolean.FALSE.equals(ReflectionTestUtils.getField(conv, "compacting")));
    }

    private static void awaitUntil(BooleanSupplier cond) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(cond.getAsBoolean()).isTrue();
    }
}
