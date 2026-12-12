package com.platform.migrationservice.jira;

import com.platform.common.error.ServiceUnavailableException;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

@Component
@Primary
class FakeJiraMemberDirectory implements JiraMemberDirectory {

    final Map<Long, Member> known = new HashMap<>();
    volatile boolean down;
    /** org가 요청을 거부한다(서비스 간 토큰이 틀림). */
    volatile boolean refused;

    void reset() {
        known.clear();
        down = false;
        refused = false;
    }

    void add(long id, String name, boolean human) {
        known.put(id, new Member(id, name, true, human));
    }

    @Override
    public Map<Long, Member> members(Collection<Long> ids) {
        if (down) {
            throw new ServiceUnavailableException("구성원 서비스에 연결할 수 없습니다");
        }
        if (refused) {
            throw com.platform.migrationservice.migration.worker.MigrationStageException.permanent(JiraCodes.ORG_REJECTED);
        }
        return known.values().stream().filter(m -> ids.contains(m.id())).collect(Collectors.toMap(Member::id, m -> m));
    }
}
