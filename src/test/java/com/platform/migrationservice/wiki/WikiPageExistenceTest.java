package com.platform.migrationservice.wiki;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WikiPageExistenceTest {

    @Test
    void 있다는_기억은_주체마다_따로라_볼_수_없는_주체에게_새지_않는다() {
        // Codex 63 P2 — pages:exists는 권한을 탄다. 문서 id만으로 기억하면 다른 요청자에게도 "있다"고 답했다.
        WikiImportApi wiki = Mockito.mock(WikiImportApi.class);
        WikiUploadClient uploads = Mockito.mock(WikiUploadClient.class);
        WikiUploadClient.Info modern = new WikiUploadClient.Info(false, "S3", false, List.of(), "proxy", null,
                1L << 30, 1L << 24, 1L << 24, 10_000, null, null);
        when(uploads.info(anyLong())).thenReturn(modern);
        when(wiki.pagesExist(eq(1L), anyCollection(), any()))
                .thenReturn(new WikiImportApi.PagesExist(Set.of(42L), Map.of()));
        when(wiki.pagesExist(eq(2L), anyCollection(), any()))
                .thenReturn(new WikiImportApi.PagesExist(Set.of(), Map.of()));
        WikiPageExistence existence = new WikiPageExistence(wiki, uploads);

        assertThat(existence.exists(1L, 42L)).isTrue();
        assertThat(existence.exists(1L, 42L)).isTrue();
        assertThat(existence.exists(2L, 42L)).isFalse();
        verify(wiki, times(1)).pagesExist(eq(1L), anyCollection(), any());
        verify(wiki, times(1)).pagesExist(eq(2L), anyCollection(), any());

        // 휴지통 반영은 그 문서의 기억을 주체와 무관하게 모두 버린다
        existence.forget(42L);
        assertThat(existence.exists(1L, 42L)).isTrue();
        verify(wiki, times(2)).pagesExist(eq(1L), anyCollection(), any());
    }
}
