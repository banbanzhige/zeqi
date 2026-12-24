package com.zeqi.worker.boss;

import com.zeqi.application.service.BossService;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BossRepeatChatTest {
    @ParameterizedTest
    @CsvSource({
            "立即沟通,false,true,false,NONE",
            "无回执,false,true,false,NONE",
            "立即沟通,true,true,false,NONE",
            "继续沟通,false,false,false,NONE",
            "继续沟通,true,true,false,NONE",
            "立即沟通,,true,false,NONE",
            "继续沟通,,false,false,NONE",
            "已关闭,true,false,false,NONE",
            "继续沟通,true,false,true,NONE",
            "立即沟通,false,true,false,LIMIT_REACHED",
            "立即沟通,false,true,false,VERIFICATION_REQUIRED",
            "立即沟通,false,true,false,LOGIN_REQUIRED"
    })
    void checksExistingChatAndPostSendBlocks(
            String text, Boolean enabled, boolean clicksSend, boolean emptyMessages, DeliveryBlock block
    ) throws Exception {
        BossService service = mock(BossService.class);
        Boss boss = new Boss(service, null, null);
        BossConfig config = new BossConfig();
        config.setAllowRepeatChat(enabled);
        config.setSayHi("您好，希望进一步沟通。");
        config.setRepeatChatMessages(emptyMessages ? " \n\t" : "\n  自定义跟进消息  \n\n");
        config.setEnableAI(true);
        boss.setConfig(config);
        Page listing = mock(Page.class);
        Page detail = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        Locator button = mock(Locator.class);
        Locator input = mock(Locator.class);
        Locator send = mock(Locator.class);
        Locator verification = mock(Locator.class);
        Locator loginDialog = mock(Locator.class);
        Locator limitDialog = mock(Locator.class);
        AtomicBoolean clicked = new AtomicBoolean();
        when(listing.context()).thenReturn(context);
        when(context.newPage()).thenReturn(detail);
        when(detail.locator("a.btn-startchat, a.op-btn-chat")).thenReturn(button);
        when(button.count()).thenReturn(1);
        when(button.first()).thenReturn(button);
        boolean missingReceipt = "无回执".equals(text);
        when(button.textContent()).thenReturn(missingReceipt ? "立即沟通" : text);
        when(detail.evaluate(contains("const matched = own.filter"), anyString())).thenAnswer(invocation ->
                java.util.Map.of("count", clicked.get() && !missingReceipt ? 2 : 1, "delivered", true));
        when(detail.locator("div#chat-input.chat-input[contenteditable='true'], textarea.input-area")).thenReturn(input);
        when(input.count()).thenReturn(1);
        when(input.first()).thenReturn(input);
        when(input.isVisible()).thenReturn(true);
        when(input.evaluate(anyString())).thenReturn("textarea");
        when(detail.locator("div.send-message, button[type='send'].btn-send, button.btn-send")).thenReturn(send);
        when(send.count()).thenReturn(1);
        when(send.first()).thenReturn(send);
        doAnswer(invocation -> {
            clicked.set(true);
            return null;
        }).when(send).click();
        when(detail.url()).thenAnswer(invocation -> clicked.get() && block.loginExpired()
                ? "https://www.zhipin.com/web/user/?ka=header-login"
                : "https://www.zhipin.com/job_detail/test.html");
        when(detail.locator(contains(".geetest_panel"))).thenReturn(verification);
        when(verification.count()).thenAnswer(invocation -> clicked.get() && block == DeliveryBlock.VERIFICATION_REQUIRED ? 1 : 0);
        when(detail.locator(contains(".login-register-dialog"))).thenReturn(loginDialog);
        when(detail.locator(contains("[class*='limit-dialog']"))).thenReturn(limitDialog);
        when(limitDialog.filter(any(Locator.FilterOptions.class))).thenReturn(limitDialog);
        when(limitDialog.count()).thenAnswer(invocation -> clicked.get() && block == DeliveryBlock.LIMIT_REACHED ? 1 : 0);
        boss.setPage(listing);
        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(1L);
        job.setEncryptId("test");
        if ("继续沟通".equals(text)) job.setJobDescription("已有会话不会调用AI重新分析此JD");
        try (var ignored = mockStatic(PlaywrightUtil.class);
             var navigators = mockConstruction(BossChatNavigator.class, (navigator, construction) -> {
                 when(navigator.open(any(), anyBoolean(), anyBoolean(), any(), anyLong())).thenAnswer(invocation -> {
                     button.click();
                     return new BossChatNavigator.Chat(detail, input, "继续沟通".equals(text));
                 });
             })) {
            Boss.SingleDeliverResult result = boss.deliverSingleJobWithResult(job, null, null, null, null, null, null);
            assertEquals(clicksSend && !missingReceipt && block == DeliveryBlock.NONE, result.success());
            assertEquals(block, result.block());
            assertEquals(missingReceipt || block == DeliveryBlock.VERIFICATION_REQUIRED || block == DeliveryBlock.LOGIN_REQUIRED,
                    result.unconfirmed());
            BossChatNavigator navigator = navigators.constructed().getFirst();
            if (missingReceipt || block == DeliveryBlock.VERIFICATION_REQUIRED || block == DeliveryBlock.LOGIN_REQUIRED) {
                verify(navigator).preservePage(detail);
            }
            verify(navigator).close();
        }
        verify(button, times(clicksSend ? 1 : 0)).click();
        verify(input, times(clicksSend ? 1 : 0)).fill("继续沟通".equals(text) ? "自定义跟进消息" : config.getSayHi());
        verify(send, times(clicksSend ? 1 : 0)).click();
        verify(service, times(clicksSend && !missingReceipt && block == DeliveryBlock.NONE ? 1 : 0))
                .updateDeliveryStatus(eq("test"), isNull(), eq("已投递"));
        if (block == DeliveryBlock.NONE && !missingReceipt) {
            verify(detail).close();
        } else if (missingReceipt) {
            verify(detail, never()).close();
        }
    }

    @Test
    void selectsOnlyNonBlankLinesAndKeepsUserText() {
        BossConfig config = new BossConfig();
        config.setRepeatChatMessages("\r\n 第一条 \r\n\t\r\n第二条？\r\n");
        for (int i = 0; i < 100; i++) {
            assertTrue(java.util.Set.of("第一条", "第二条？").contains(config.randomRepeatChatMessage()));
        }
        config.setRepeatChatMessages(" \n\t\r\n");
        assertNull(config.randomRepeatChatMessage());
        config.setRepeatChatMessages(null);
        assertNull(config.randomRepeatChatMessage());
    }

    @Test
    void includesSixDefaultFollowUpMessages() {
        BossConfig config = new BossConfig();
        assertEquals(6, config.getRepeatChatMessages().lines().count());
        assertTrue(config.getRepeatChatMessages().contains("请问贵公司还招人吗？"));
    }
}
