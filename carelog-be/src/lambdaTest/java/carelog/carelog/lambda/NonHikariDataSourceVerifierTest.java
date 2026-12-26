package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 만들어진 DataSource가 HikariDataSource가 아니면 Lambda 기동을 멈춘다(RPL-636 보강). */
class NonHikariDataSourceVerifierTest {

    @Test
    void plainDataSourceStopsStartupWithoutEchoingItsConfiguration() {
        BeanPostProcessor verifier = LambdaRuntimeConfiguration.lambdaDataSourceVerifier();
        DataSource plain = new SimpleDriverDataSource();
        assertThatThrownBy(() -> verifier.postProcessAfterInitialization(plain, "dataSource"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HikariDataSource")
                .hasMessageContaining("dataSource");
    }

    @Test
    void nonDataSourceBeansPassThrough() {
        BeanPostProcessor verifier = LambdaRuntimeConfiguration.lambdaDataSourceVerifier();
        Object bean = new Object();
        org.assertj.core.api.Assertions.assertThat(verifier.postProcessAfterInitialization(bean, "other")).isSameAs(bean);
    }
}
