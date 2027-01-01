package com.jobai.backend.domain.crawler.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobai.backend.domain.crawler.service.CollectResult.IncompleteReason;
import com.jobai.backend.domain.crawler.spec.SpecLoader;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 목록을 끝까지 받았는지 판단하는 규칙. 네트워크는 쓰지 않는다. */
class CollectCompletenessTest {

    /** pages: 쪽마다 준 건수. wrapper: 응답 틀(@ 자리에 공고 배열) */
    @ParameterizedTest(name = "{0} {1} {2}")
    @CsvSource(delimiter = ';', nullValues = "-", value = {
            "none;        5;          {'list':@};                              -",
            "none;        5;          {'list':@,'total':5};                    -",
            "none;        5;          {'list':@,'totalSize':'12'};             FEWER_THAN_TOTAL",
            "none;        5;          {'list':@,'meta':{'total_count':12}};    FEWER_THAN_TOTAL",
            "none;        5;          {'list':@,'stats':{'total':999}};        -",
            "none;        5;          {'list':@,'total':3};                    -",
            "none;        0;          {'list':@};                              EMPTY",
            "none;        0;          {'error':'점검 중'};                     EMPTY",
            "page_number; 10,10,4,0;  {'list':@};                              -",
            "page_number; 10,10,0;    {'list':@};                              END_UNCERTAIN",
            "page_number; 10,10,0;    {'list':@,'total':20};                   -",
            "page_number; 7,0;        {'list':@};                              -",
            "page_number; 100,0;      {'list':@};                              END_UNCERTAIN",
            "page_number; 7,0;        {'list':@,'total':9};                    FEWER_THAN_TOTAL",
            "offset;      10,0;       {'list':@};                              END_UNCERTAIN",
            "page_number; 7,0;        {'list':@,'total':7};                    -",
            "page_number; 10,6,8,0;   {'list':@};                              SKIPPED_ITEMS",
            "page_number; 10,10,10,1; {'list':@};                              MAX_PAGES",
            "offset;      10,4,0;     {'list':@};                              SKIPPED_ITEMS"})
    void judges(String type, String pages, String wrapper, IncompleteReason expected) throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        int next = 0;
        for (String n : pages.split(",")) {
            int from = next, to = from + Integer.parseInt(n);
            next = to;
            String list = IntStream.range(from, to).mapToObj(i -> "{'id':" + i + "}").collect(Collectors.joining(",", "[", "]"));
            server.expect(anything()).andRespond(withSuccess(wrapper.replace("@", list).replace('\'', '"'), MediaType.APPLICATION_JSON));
        }
        var spec = new SpecLoader().loadFromString("""
                source_type: json
                list: {url: "http://fake.test/jobs", response_path: list}
                pagination: {type: %s, param: p, size: 100, max_pages: 4}
                fields: {job_id: id}
                """.formatted(type));

        CollectResult result = new DeclarativeCrawler(builder, new ObjectMapper()).collectWithStatus(spec);

        assertThat(result.incompleteReason()).isEqualTo(expected);
        assertThat(result.records()).hasSize(next);
    }

    /** 저장할 때 번호 앞뒤 공백을 지우므로, 공백만 다른 두 공고는 한 건이다. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = ';', nullValues = "-", value = {
            "json;          ' A ';  FEWER_THAN_TOTAL",
            "json;          'B';    -",
            "embedded_json; ' A ';  FEWER_THAN_TOTAL",
            "embedded_json; 'B';    -"})
    void countsIdsAsStored(String type, String secondId, IncompleteReason expected) throws Exception {
        String json = "{\"total\":2,\"list\":[{\"id\":\"A\"},{\"id\":\"" + secondId + "\"}]}";
        boolean embedded = type.equals("embedded_json");
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer.bindTo(builder).build().expect(anything()).andRespond(embedded
                ? withSuccess("<script id=\"__NEXT_DATA__\">" + json + "</script>", MediaType.TEXT_HTML)
                : withSuccess(json, MediaType.APPLICATION_JSON));
        var spec = new SpecLoader().loadFromString("""
                source_type: %s
                list: {url: "http://fake.test/jobs", response_path: list}
                pagination: {type: none}
                fields: {job_id: id}
                """.formatted(type));

        assertThat(new DeclarativeCrawler(builder, new ObjectMapper()).collectWithStatus(spec).incompleteReason()).isEqualTo(expected);
    }
}
