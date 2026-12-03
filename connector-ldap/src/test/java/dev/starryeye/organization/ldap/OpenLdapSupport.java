package dev.starryeye.organization.ldap;

import dev.starryeye.organization.ldap.fixture.OpenLdapContainer;
import dev.starryeye.organization.ldap.strategy.DitStrategy;
import dev.starryeye.organization.ldap.strategy.GroupOfNamesStrategy;
import dev.starryeye.organization.ldap.strategy.LdapMappingStrategy;
import dev.starryeye.organization.ldap.strategy.SkippedEntryObserver;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.LdapContextSource;

import java.time.Clock;
import java.time.Duration;

/**
 * 실제 OpenLDAP 시험({@code OpenLdap*Test})이 함께 쓰는 결선. 운영과 같은 컨텍스트 소스·템플릿·전략을 만든다.
 */
final class OpenLdapSupport {

    private OpenLdapSupport() {
    }

    /**
     * 접속 정보(주소·베이스·서비스 계정)를 채우고, 재시도 대기를 짧게 둔다. 같은 객체를 돌려준다.
     */
    static LdapProperties 서비스_계정으로(OpenLdapContainer ldap, LdapProperties properties) {
        properties.setUrls(java.util.List.of(ldap.접속_주소()));
        properties.setBaseDn(OpenLdapContainer.BASE_DN);
        properties.setBindDn(OpenLdapContainer.SERVICE_DN);
        properties.setBindPassword(OpenLdapContainer.SERVICE_PASSWORD);
        properties.setRetryMinBackoff(Duration.ofMillis(10));
        properties.setRetryMaxBackoff(Duration.ofMillis(50));
        return properties;
    }

    /** 운영과 같은 결선({@link LdapConfig#ldapContextSource} → {@link LdapTemplates#configured}) 의 템플릿. */
    static LdapTemplate 템플릿(LdapProperties properties) {
        try {
            LdapContextSource contextSource = new LdapConfig().ldapContextSource(properties);
            contextSource.afterPropertiesSet();
            return LdapTemplates.configured(contextSource);
        } catch (Exception e) {
            throw new IllegalStateException("LDAP 컨텍스트 소스를 만들지 못했다", e);
        }
    }

    static LdapMappingStrategy 전략(LdapProperties properties) {
        Clock 시계 = Clock.systemUTC();
        return "dit".equalsIgnoreCase(properties.getStrategy())
                ? new DitStrategy(properties, 시계, SkippedEntryObserver.NOOP)
                : new GroupOfNamesStrategy(properties, 시계, SkippedEntryObserver.NOOP);
    }
}
