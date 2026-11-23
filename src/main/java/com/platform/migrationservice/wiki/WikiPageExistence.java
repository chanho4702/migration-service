package com.platform.migrationservice.wiki;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * "위키에 이 문서가 아직 있나"(감사 S-47). 예전에는 단계마다 {@code GET /pages/{id}}(첨부 전량 포함)를 따로 불러
 * 문서 하나에 4~6번 왕복했다. 지금은 가벼운 {@code POST /pages:exists}를 쓰고, "있다"는 답을 30초 기억한다
 * (한 항목이 RESOLVE → VERIFY로 흐르는 사이에 같은 질문이 반복된다). "없다"는 기억하지 않는다 — 곧 만들어진다.
 * 옛 위키(E-2.7 없음)면 예전처럼 문서 조회로 판정한다.
 *
 * <p>기억은 (주체, 문서) 쌍으로 한다(Codex 63) — {@code pages:exists}·문서 조회는 권한을 탄다. 한 주체에게 보이는
 * 문서를 문서 id만으로 기억하면 그 문서를 못 보는 다른 주체(다른 잡 요청자)에게도 "있다"고 답해, RESOLVE가 볼 수 없는
 * 문서를 살아 있는 대상으로 오판한다.</p>
 */
@Component
@RequiredArgsConstructor
public class WikiPageExistence {

    private final WikiImportApi wiki;
    private final WikiUploadClient info;
    private record Key(long actorId, long pageId) {
    }

    private final Cache<Key, Boolean> present = Caffeine.newBuilder()
            .maximumSize(200_000).expireAfterWrite(Duration.ofSeconds(30)).build();

    public boolean exists(long actorId, long pageId) {
        Key key = new Key(actorId, pageId);
        if (present.getIfPresent(key) != null) {
            return true;
        }
        boolean found = info.info(actorId).legacy()
                ? wiki.getPage(actorId, pageId).isPresent()
                : wiki.pagesExist(actorId, List.of(pageId), List.of()).existing().contains(pageId);
        if (found) {
            present.put(key, Boolean.TRUE);
        }
        return found;
    }

    /** 문서를 지웠거나(휴지통) 지워진 것을 확인했다 — 기억을 버린다. */
    public void forget(long pageId) {
        // 주체마다 따로 기억하므로 그 문서의 기억을 모두 버린다(드문 일 — 델타 휴지통 반영 때만)
        present.asMap().keySet().removeIf(key -> key.pageId() == pageId);
    }
}
