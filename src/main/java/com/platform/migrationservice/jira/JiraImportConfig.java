package com.platform.migrationservice.jira;

import com.platform.proto.org.v1.PermissionServiceGrpc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class JiraImportConfig {

    /** 테스트는 FakeJiraMemberDirectory(@Primary)가 대체한다. */
    @Bean
    JiraMemberDirectory grpcJiraMemberDirectory(io.grpc.ManagedChannel orgChannel) {
        return new GrpcJiraMemberDirectory(PermissionServiceGrpc.newBlockingStub(orgChannel));
    }
}
