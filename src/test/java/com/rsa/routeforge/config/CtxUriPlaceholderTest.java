package com.rsa.routeforge.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rsa.routeforge.audit.AuditPayloadSanitizer;
import com.rsa.routeforge.audit.RouteAuditWriter;
import com.rsa.routeforge.audit.StepCallAuditWriter;
import com.rsa.routeforge.auth.AuthTokenProvider;
import com.rsa.routeforge.crypto.CipherRegistry;
import com.rsa.routeforge.error.ErrorEnvelopeFactory;
import com.rsa.routeforge.error.ExceptionTranslator;
import com.rsa.routeforge.openapi.OpenApiValidatorRegistry;
import com.rsa.routeforge.partner.PartnerResolverService;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** A call step can take its URL from the context with ${ctx.path}, limited to allowed hosts. */
class CtxUriPlaceholderTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private DefaultCamelContext camelContext;
    private ApplicationContext beans;
    private ProducerTemplate producer;
    private OrchestrationEngine engine;

    @BeforeEach
    void setUp() {
        camelContext = new DefaultCamelContext();
        beans = mock(ApplicationContext.class);
        producer = mock(ProducerTemplate.class);
        AuditPayloadSanitizer sanitizer = mock(AuditPayloadSanitizer.class);
        when(sanitizer.sanitizeHeaders(any())).thenReturn("{}");
        EngineProperties props = new EngineProperties();
        props.getDownstream().setDynamicUriAllowedHosts(List.of("Partner.Example.com"));
        engine = new OrchestrationEngine(new ExceptionTranslator(500), producer, beans, new JoltTransformer(), mapper,
                props, new ErrorEnvelopeFactory(mapper), mock(EngineMetrics.class),
                mock(StepCallAuditWriter.class), mock(RouteAuditWriter.class), sanitizer,
                new CipherRegistry(List.of()), mock(AuthTokenProvider.class),
                mock(ExecutorService.class), mock(PartnerResolverService.class), mock(OpenApiValidatorRegistry.class));
        // puts the URL in the context, as a DB lookup step would
        when(beans.getBean("load")).thenReturn((OrchestrationBusinessLogic) ctx ->
                ctx.put("kyc", Map.of("return_url", ((Map<?, ?>) ctx.get("input")).get("url"))));
    }

    @AfterEach
    void tearDown() {
        camelContext.stop();
    }

    @Test
    void urlFromContextIsCalledAsIs() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(ok());

        Exchange ex = run("${ctx.kyc.return_url}", "https://partner.example.com/kyc/return?ref=A1&x=y");

        ArgumentCaptor<String> uri = ArgumentCaptor.forClass(String.class);
        verify(producer).request(uri.capture(), any(Processor.class));
        assertEquals("https://partner.example.com/kyc/return?ref=A1&x=y&bridgeEndpoint=true&throwExceptionOnFailure=false",
                uri.getValue());
        assertEquals(200, ex.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE));
    }

    @Test
    void contextBaseUrlAndEncodedQueryValueCanBeCombined() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(ok());

        run("${ctx.kyc.return_url}/status?id={{input.id}}", "https://partner.example.com/api");

        ArgumentCaptor<String> uri = ArgumentCaptor.forClass(String.class);
        verify(producer).request(uri.capture(), any(Processor.class));
        assertTrue(uri.getValue().startsWith("https://partner.example.com/api/status?id=a%26b%3Dc&"), uri.getValue());
    }

    @Test
    void hostNotAllowedIsRefused() throws Exception {
        Exchange ex = run("${ctx.kyc.return_url}", "https://10.0.0.5/admin");

        verifyNoInteractions(producer);
        assertEquals("DYNAMIC_URI_NOT_ALLOWED", body(ex).at("/error/code").asText(), body(ex).toString());
    }

    @Test
    void nonHttpSchemeIsRefused() throws Exception {
        Exchange ex = run("${ctx.kyc.return_url}", "file://partner.example.com/etc/passwd");

        verifyNoInteractions(producer);
        assertEquals("DYNAMIC_URI_NOT_ALLOWED", body(ex).at("/error/code").asText());
    }

    @Test
    void lookalikeHostIsRefused() throws Exception {
        Exchange ex = run("${ctx.kyc.return_url}", "https://partner.example.com.evil.net/x");

        verifyNoInteractions(producer);
        assertEquals("DYNAMIC_URI_NOT_ALLOWED", body(ex).at("/error/code").asText());
    }

    @Test
    void missingValueIsRefused() throws Exception {
        Exchange ex = run("${ctx.kyc.nothing}", "https://partner.example.com/x");

        verifyNoInteractions(producer);
        assertEquals("URI_PLACEHOLDER_UNRESOLVED", body(ex).at("/error/code").asText());
    }

    private Exchange run(String uri, String urlInContext) throws Exception {
        OrchestrationStep call = new OrchestrationStep("callPartner", "call", uri, "POST", null, null, "partner", null,
                null, null, null, null, null, null, null, null, null, null, null);
        TransactionConfig cfg = new TransactionConfig("kyc-return", "/test/kyc", null, null,
                List.of(OrchestrationStep.businessLogic("load", "load"), call), null,
                null, "POST", null, null, null, null);
        Exchange ex = new DefaultExchange(camelContext);
        ex.getIn().setBody(mapper.writeValueAsString(Map.of("url", urlInContext, "id", "a&b=c")));
        engine.execute(cfg, ex);
        return ex;
    }

    private Exchange ok() {
        Exchange ex = new DefaultExchange(camelContext);
        ex.getMessage().setBody("{\"status\":\"OK\"}");
        ex.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, 200);
        return ex;
    }

    private JsonNode body(Exchange ex) throws Exception {
        return mapper.readTree(ex.getIn().getBody(String.class));
    }
}
