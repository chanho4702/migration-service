package com.platform.migrationservice.jira;

import com.platform.common.error.ServiceUnavailableException;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.permission.GrpcPermissionClient;
import com.platform.proto.org.v1.Action;
import com.platform.proto.org.v1.CheckPermissionRequest;
import com.platform.proto.org.v1.CheckPermissionResponse;
import com.platform.proto.org.v1.GetMembersRequest;
import com.platform.proto.org.v1.GetMembersResponse;
import com.platform.proto.org.v1.Grant;
import com.platform.proto.org.v1.ListUserGrantsRequest;
import com.platform.proto.org.v1.ListUserGrantsResponse;
import com.platform.proto.org.v1.PermissionServiceGrpc;
import com.platform.proto.org.v1.ResourceType;
import com.platform.proto.org.v1.Role;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Jira 이관이 org-service에 묻는 두 가지 — 전역 관리자인가, 이 구성원이 사람인가. */
class JiraOrgCallsTest {

    private static final long VIEWER = 1;
    private static final long ADMIN = 2;
    private volatile Status fail;
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void start() throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(new PermissionServiceGrpc.PermissionServiceImplBase() {
            @Override
            public void checkPermission(CheckPermissionRequest r, StreamObserver<CheckPermissionResponse> out) {
                boolean global = r.getResourceType() == ResourceType.GLOBAL && r.getResourceId().isEmpty();
                answer(out, CheckPermissionResponse.newBuilder().setAllowed(global
                        && (r.getUserId() == ADMIN || r.getUserId() == VIEWER && r.getAction() == Action.VIEW)).build());
            }

            @Override
            public void listUserGrants(ListUserGrantsRequest r, StreamObserver<ListUserGrantsResponse> out) {
                answer(out, ListUserGrantsResponse.newBuilder().addGrants(Grant.newBuilder().setResourceType(ResourceType.GLOBAL)
                        .setRole(r.getUserId() == ADMIN ? Role.ROLE_ADMIN : Role.VIEWER)).build());
            }

            @Override
            public void getMembers(GetMembersRequest r, StreamObserver<GetMembersResponse> out) {
                answer(out, GetMembersResponse.getDefaultInstance());
            }

            private <T> void answer(StreamObserver<T> out, T value) {
                if (fail != null) {
                    out.onError(fail.asRuntimeException());
                    return;
                }
                out.onNext(value);
                out.onCompleted();
            }
        }).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    void 전역_열람자는_전역_관리자가_아니다() {
        GrpcPermissionClient client = new GrpcPermissionClient(PermissionServiceGrpc.newBlockingStub(channel));
        assertThat(client.accessibleSpaces(VIEWER).all()).isTrue();
        assertThat(client.isGlobalAdmin(VIEWER)).isFalse();
        assertThat(client.isGlobalAdmin(ADMIN)).isTrue();
        fail = Status.UNAVAILABLE;
        assertThatThrownBy(() -> client.isGlobalAdmin(3)).isInstanceOf(ServiceUnavailableException.class);
        fail = Status.UNAUTHENTICATED;
        assertThat(client.isGlobalAdmin(4)).isFalse();
    }

    @Test
    void 구성원_조회는_기다리면_되는_실패와_사람이_고칠_실패를_가른다() {
        GrpcJiraMemberDirectory directory = new GrpcJiraMemberDirectory(PermissionServiceGrpc.newBlockingStub(channel));
        for (Status down : List.of(Status.UNAVAILABLE, Status.DEADLINE_EXCEEDED)) {
            fail = down;
            assertThatThrownBy(() -> directory.members(List.of(1L))).isInstanceOf(ServiceUnavailableException.class);
        }
        for (Status refused : List.of(Status.UNAUTHENTICATED, Status.UNIMPLEMENTED, Status.INVALID_ARGUMENT)) {
            fail = refused;
            assertThatThrownBy(() -> directory.members(List.of(1L))).isInstanceOfSatisfying(MigrationStageException.class, e -> {
                assertThat(e.getCode()).isEqualTo("ORG_REJECTED");
                assertThat(e.isRetryable()).isFalse();
            });
        }
    }
}
