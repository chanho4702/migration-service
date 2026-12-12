package com.platform.migrationservice.jira;

import com.platform.common.error.ServiceUnavailableException;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.permission.GrpcPermissionClient;
import com.platform.proto.org.v1.GetMembersRequest;
import com.platform.proto.org.v1.MemberInfo;
import com.platform.proto.org.v1.PermissionServiceGrpc;
import io.grpc.StatusRuntimeException;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
public class GrpcJiraMemberDirectory implements JiraMemberDirectory {

    /** 한 요청의 id 상한(org proto 계약). */
    private static final int BATCH = 200;

    private final PermissionServiceGrpc.PermissionServiceBlockingStub stub;

    public GrpcJiraMemberDirectory(PermissionServiceGrpc.PermissionServiceBlockingStub stub) {
        this.stub = stub;
    }

    @Override
    public Map<Long, Member> members(Collection<Long> ids) {
        Map<Long, Member> found = new HashMap<>();
        List<Long> all = new ArrayList<>(new LinkedHashSet<>(ids));
        for (int from = 0; from < all.size(); from += BATCH) {
            try {
                for (MemberInfo m : stub.withDeadlineAfter(10, TimeUnit.SECONDS).getMembers(GetMembersRequest.newBuilder()
                        .addAllIds(all.subList(from, Math.min(from + BATCH, all.size()))).build()).getMembersList()) {
                    found.put(m.getId(), new Member(m.getId(), m.getDisplayName(), "ACTIVE".equals(m.getStatus()),
                            !"AGENT".equals(m.getKind())));
                }
            } catch (StatusRuntimeException e) {
                // 짝짓기를 확인하지 못했는데 "없는 사람"이라고 답하면 작성자가 조용히 떨어진다
                log.error("org 구성원 조회 실패: {}", e.getStatus().getCode());
                if (GrpcPermissionClient.isUnavailable(e)) {
                    throw new ServiceUnavailableException("구성원 서비스에 연결할 수 없습니다");
                }
                // 토큰이 틀렸거나 없는 메서드다 — 기다려도 낫지 않으니 작업을 멈추고 사람에게 알린다
                throw MigrationStageException.permanent(JiraCodes.ORG_REJECTED);
            }
        }
        return found;
    }
}
