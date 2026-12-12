package com.platform.migrationservice.jira;

import java.util.Collection;
import java.util.Map;

/** org-service의 구성원 조회 — 사람 짝짓기가 실제 사람(AI 직원 아님)을 가리키는지 확인한다. 테스트는 페이크로 바꾼다. */
public interface JiraMemberDirectory {

    record Member(long id, String name, boolean active, boolean human) {
    }

    /** 없는 id는 결과에 없다. org에 닿지 못하면 503 예외, org가 요청을 거부하면 다시 하지 않을 실패를 낸다(빈 결과로 삼키지 않는다). */
    Map<Long, Member> members(Collection<Long> ids);
}
