package carelog.carelog.preparation;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.customerevent.domain.*;
import carelog.carelog.user.domain.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** revision-aware 복귀 후보와 최신 프로세스가 단일 합성 DB를 공유하는 시험이다. */
@SpringBootTest(classes=CarelogApplication.class,webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"server.address=127.0.0.1"})
@ActiveProfiles("test") @Import(PostgreSqlTestContainerConfiguration.class)
@EnabledIfEnvironmentVariable(named="CARELOG_ROLLBACK_JAR", matches=".+")
class RevisionAwareRollbackIntegrationTest {
    @Autowired UserRepository users; @Autowired CustomerEventRepository events; @Autowired PostgreSQLContainer<?> database; @LocalServerPort int newPort;
    private HttpResponse<String> request(int port,String method,UUID event,UUID org,UUID actor,UUID publicId,String body) throws Exception {
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/customer-events/"+event)).header("X-Gateway-Secret","test-gateway-internal-secret").header("X-User-Id",actor.toString()).header("X-Organization-Id",org.toString()).header("X-Role","MANAGER").header("X-Public-Id",publicId.toString()).header("Content-Type","application/json");
        return HttpClient.newHttpClient().send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void revisionAwareRollbackPreservesConditionalWrites() throws Exception {
        UUID org=UUID.randomUUID(), actor=UUID.randomUUID(), pub=UUID.randomUUID();
        User c=User.builder().name("합성 고객").role(UserRole.CUSTOMER).build(); c.assignOrganization(org); users.saveAndFlush(c);
        CustomerEvent e=CustomerEvent.createPlanned(c,OffsetDateTime.parse("2026-12-01T10:00:00Z"),"원본 목적","기존 메모"); e.assignOrganization(org); events.saveAndFlush(e); UUID id=e.getPublicId();
        int oldPort; try(ServerSocket socket=new ServerSocket(0,0,InetAddress.getByName("127.0.0.1"))) {oldPort=socket.getLocalPort();}
        Path log=Files.createTempFile("carelog-rollback-aware-", ".log");
        Path jar=Path.of(System.getenv("CARELOG_ROLLBACK_JAR"));
        String jarHash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        assertEquals("4875101f7721ca88910d83f92285f1a27839e8ba3130882589afbc30ab529329",jarHash,"revision-aware 복귀 바이너리 불일치");
        ProcessBuilder b=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-jar",jar.toString(),
            "--server.address=127.0.0.1","--server.port="+oldPort,"--spring.datasource.url="+database.getJdbcUrl(),"--spring.datasource.username="+database.getUsername(),"--spring.datasource.password="+database.getPassword(),
            "--spring.flyway.enabled=true","--spring.data.redis.host=127.0.0.1","--spring.data.redis.port=6379","--jwt.secret-key=test-signing-key-with-at-least-thirty-two-bytes-for-hs256","--jwt.access-token-validity=3600000","--jwt.refresh-token-validity=86400000","--gateway.internal-secret=test-gateway-internal-secret");
        b.redirectErrorStream(true).redirectOutput(log.toFile()); Process old=b.start();
        try {
            boolean ready=false; for(int i=0;i<200 && old.isAlive();i++) {try { if(request(oldPort,"GET",id,org,actor,pub,null).statusCode()==200) {ready=true;break;} } catch(Exception ignored) {} Thread.sleep(200); }
            assertTrue(ready,()->"old process did not start: "+readLog(log));
            assertTrue(readLog(log).contains("Successfully validated"),"구버전 Flyway 검증 로그를 찾지 못함");
            var disabled=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+oldPort+"/api/v1/customer-events/"+id+"/ai-memo-append"))
                .header("X-Gateway-Secret","test-gateway-internal-secret").header("X-User-Id",actor.toString()).header("X-Organization-Id",org.toString()).header("X-Role","MANAGER").header("X-Public-Id",pub.toString()).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{}" )).build();
            assertEquals(500,HttpClient.newHttpClient().send(disabled,HttpResponse.BodyHandlers.ofString()).statusCode());
            assertTrue(readLog(log).contains("NoResourceFoundException"), () -> "미등록 경로 예외를 확인하지 못함: " + readLog(log));
            // V12 이후 최신 버전에서 저장한 후 revision-aware 후보로 복귀한 경로다.
            assertEquals(200,request(newPort,"PATCH",id,org,actor,pub,"{\"note\":\"신형 저장\",\"expectedRevision\":0}").statusCode());
            assertEquals(200,request(oldPort,"PATCH",id,org,actor,pub,"{\"note\":\"복귀 후 저장\",\"expectedRevision\":1}").statusCode());
            assertEquals(409,request(oldPort,"PATCH",id,org,actor,pub,"{\"note\":\"오래된 저장\",\"expectedRevision\":1}").statusCode());
            assertEquals(409,request(oldPort,"PATCH",id,org,actor,pub,"{\"note\":\"revision 누락\"}").statusCode());
            assertEquals("복귀 후 저장",events.findByOrganizationIdAndPublicId(org,id).orElseThrow().getNote());
            assertEquals(200,request(newPort,"PATCH",id,org,actor,pub,"{\"note\":\"재전환 후 저장\",\"expectedRevision\":2}").statusCode());
            assertEquals("재전환 후 저장",events.findByOrganizationIdAndPublicId(org,id).orElseThrow().getNote());
        } finally { old.destroy(); if(!old.waitFor(10,TimeUnit.SECONDS)) old.destroyForcibly(); Files.deleteIfExists(log); }
    }
    private static String readLog(Path path) { try {return Files.readString(path);} catch(Exception e) {return e.toString();} }
}
