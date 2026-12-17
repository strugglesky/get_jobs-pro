package com.getjobs.worker.liepin;

import com.getjobs.application.service.LiepinService;
import com.getjobs.worker.dto.JobProgressMessage;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static com.getjobs.worker.liepin.Locators.JOB_CARDS;
import static com.getjobs.worker.liepin.Locators.NEXT_PAGE;
import static com.getjobs.worker.liepin.Locators.PAGINATION_BOX;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LiepinSearchResultsTest {
    private final Liepin worker = new Liepin();
    private final Page page = mock(Page.class);
    private final Locator cards = mock(Locator.class);
    private final Locator next = mock(Locator.class);
    private final List<String> progress = new ArrayList<>();
    private final List<JobProgressMessage> activity = new ArrayList<>();
    private Consumer<Response> onResponse;

    @BeforeEach
    void setUp() {
        var config = new LiepinConfig();
        config.setKeywords(List.of("Java"));
        worker.setConfig(config);
        worker.setPage(page);
        worker.setProgressCallback((message, current, total) -> progress.add(message));
        worker.setActivityCallback(activity::add);
        ReflectionTestUtils.setField(worker, "liepinService", mock(LiepinService.class));

        Locator absent = mock(Locator.class);
        Locator pagination = mock(Locator.class);
        when(absent.first()).thenReturn(absent);
        when(next.first()).thenReturn(next);
        when(page.locator(anyString())).thenReturn(absent);
        when(page.locator(JOB_CARDS)).thenReturn(cards);
        when(page.locator(PAGINATION_BOX)).thenReturn(pagination);
        when(pagination.first()).thenReturn(pagination);
        when(pagination.locator("li")).thenReturn(absent);
        when(pagination.locator(NEXT_PAGE)).thenReturn(next);
        when(next.locator("button.ant-pagination-item-link")).thenReturn(absent);
        doAnswer(call -> {
            onResponse = call.getArgument(0);
            return null;
        }).when(page).onResponse(any());
        doAnswer(call -> {
            BooleanSupplier condition = call.getArgument(0);
            if (!condition.getAsBoolean()) {
                throw new TimeoutError("No search results");
            }
            return null;
        }).when(page).waitForCondition(any(), any());
    }

    @Test
    void processesCardsWithoutPagination() {
        stubOneCard();
        when(page.waitForSelector(eq(".list-pagination-box"), any(Page.WaitForSelectorOptions.class)))
                .thenThrow(new TimeoutError("No pagination on a single page"));

        assertEquals(0, worker.execute());

        assertEquals(1, processedPages());
        assertTrue(progress.contains("【Java】关键词投递完成！"));
    }

    @Test
    void followsNextPageWhenAvailable() {
        stubOneCard();
        when(next.count()).thenReturn(1, 0);

        worker.execute();

        verify(next).click();
        assertEquals(2, processedPages());
    }

    @Test
    void continuesWithTheNextKeywordAfterAnEmptyResponse() {
        var config = new LiepinConfig();
        config.setKeywords(List.of("Java", "Python"));
        worker.setConfig(config);
        when(page.navigate(anyString())).thenAnswer(call -> {
            if (call.<String>getArgument(0).endsWith("&key=Java")) {
                Response response = mock(Response.class);
                when(response.url()).thenReturn("https://www.liepin.com/api/com.liepin.searchfront4c.pc-search-job");
                when(response.status()).thenReturn(200);
                when(response.text()).thenReturn("{\"data\":{\"jobCardList\":[]}}");
                onResponse.accept(response);
            } else {
                stubOneCard();
            }
            return null;
        });

        worker.execute();

        assertTrue(progress.contains("猎聘【Java】第 1 页没有匹配岗位"));
        assertTrue(progress.contains("【Python】关键词投递完成！"));
        assertEquals(1, processedPages());
    }

    @Test
    void reportsAResultLoadingErrorWhenThereAreNoCardsOrEmptyResponse() {
        var error = assertThrows(IllegalStateException.class, worker::execute);

        assertTrue(error.getMessage().contains("猎聘【Java】第 1 页搜索结果加载超时"));
    }

    private void stubOneCard() {
        Locator card = mock(Locator.class);
        Locator absent = mock(Locator.class);
        when(card.locator(anyString())).thenReturn(absent);
        when(cards.count()).thenReturn(1);
        when(cards.nth(0)).thenReturn(card);
    }

    private long processedPages() {
        return activity.stream().filter(event -> "found".equals(event.getType())).count();
    }
}
