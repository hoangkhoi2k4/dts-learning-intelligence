package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class LocalSimulationPlaybackFixture {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final HttpClient http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(4)).build();
    private final RestClient practice;
    private final String authorization;

    LocalSimulationPlaybackFixture(String authorization) {
        this.authorization=authorization;
        var requests=new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(8));
        practice=RestClient.builder().baseUrl("http://127.0.0.1:8087").requestFactory(requests).build();
    }

    void finish(UUID attempt,boolean interrupt) throws Exception {
        play(attempt,interrupt,null);
    }

    void finishWithResponse(UUID attempt,boolean interrupt,int responseAt) throws Exception {
        play(attempt,interrupt,responseAt);
    }

    private void play(UUID attempt,boolean interrupt,Integer responseAt) throws Exception {
        String path="/api/v1/simulations/attempts/"+attempt;
        boolean completed=false;
        try {
            var media=get(path+"/playback");
            verifyMp4(media.path("videoUrl").asText());
            int duration=media.path("durationMs").asInt();
            assertTrue(duration>=8_000 && duration<=90_000,"Expected a short fixture video");
            String playback=media.path("playbackEventId").asText();
            int position=0;
            long origin=System.nanoTime();
            assertEquals("PLAYING",post(path+"/start",event(playback,position)).path("status").asText());

            if (interrupt) {
                waitUntil(origin,2500);
                post(path+"/heartbeat",event(playback,2500));
                var paused=post(path+"/interrupt",Map.of("eventId",UUID.randomUUID(),
                        "playbackEventId",playback,"reason","NETWORK"));
                assertEquals("INTERRUPTED",paused.path("status").asText());
                assertFalse(paused.hasNonNull("result"));
                var resumed=get(path+"/playback");
                assertEquals(attempt.toString(),resumed.path("attemptId").asText());
                position=resumed.path("resumeAtMs").asInt();
                assertEquals(2500,position);
                playback=resumed.path("playbackEventId").asText();
                origin=System.nanoTime();
                assertEquals("PLAYING",post(path+"/start",event(playback,position)).path("status").asText());
            }

            var ticks=new TreeSet<Integer>();
            for (int time=position+2500;time<duration;time+=2500) ticks.add(time);
            if (responseAt!=null) {
                assertTrue(responseAt>position && responseAt<duration);
                ticks.add(responseAt);
            }
            for (int time : ticks) {
                waitUntil(origin,time-position);
                if (responseAt!=null && time==responseAt) {
                    var result=practice.put().uri(path+"/response").header("Authorization",authorization)
                            .contentType(MediaType.APPLICATION_JSON).body(event(playback,time))
                            .exchange((req,res) -> decode(res.getStatusCode().value(),res.getBody()));
                    assertTrue(result.path("responseRecorded").asBoolean());
                    assertEquals(time,result.path("firstResponseMs").asInt(-1));
                } else {
                    post(path+"/heartbeat",event(playback,time));
                }
            }
            waitUntil(origin,duration-position);
            var result=post(path+"/complete",event(playback,duration));
            completed="COMPLETED".equals(result.path("status").asText());
            assertTrue(completed);
            assertEquals(responseAt==null ? 0 : 5,result.path("result").path("score").asInt(-1));
            assertEquals(responseAt!=null,result.path("result").path("responseRecorded").asBoolean());
        } finally {
            if (!completed) {
                try {
                    post(path+"/cancel",Map.of("eventId",UUID.randomUUID()));
                } catch (RuntimeException failure) {
                    System.out.println("Simulation fixture attempt cleanup requires an owner check.");
                }
            }
        }
    }

    private JsonNode get(String path) {
        return practice.get().uri(path).header("Authorization",authorization)
                .exchange((req,res) -> decode(res.getStatusCode().value(),res.getBody()));
    }

    private JsonNode post(String path,Map<String,?> body) {
        return practice.post().uri(path).header("Authorization",authorization)
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange((req,res) -> decode(res.getStatusCode().value(),res.getBody()));
    }

    private static JsonNode decode(int status,java.io.InputStream input) throws java.io.IOException {
        assertEquals(200,status,"Practice fixture request");
        var body=JSON.readTree(input.readNBytes(256_000));
        assertTrue(body.path("success").asBoolean());
        return body.path("data");
    }

    private void verifyMp4(String uri) throws Exception {
        URI url=URI.create(uri);
        assertTrue(List.of("http","https").contains(url.getScheme())
                && List.of("localhost","127.0.0.1","[::1]").contains(url.getHost())
                && List.of(8080,8888,9000).contains(url.getPort())
                && url.getUserInfo()==null && url.getRawQuery()!=null,"Media origin must be Local");
        var request=HttpRequest.newBuilder(url).header("Range","bytes=0-4095").timeout(Duration.ofSeconds(8)).build();
        var reply=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
        try (var bytes=reply.body()) {
            assertTrue(reply.statusCode()==200 || reply.statusCode()==206,"Local media response");
            byte[] header=bytes.readNBytes(16);
            assertTrue(header.length>=12,"Local media header");
            assertEquals("ftyp",new String(header,4,4,StandardCharsets.US_ASCII));
        }
    }

    private static Map<String,?> event(String playback,int position) {
        return Map.of("eventId",UUID.randomUUID(),"playbackEventId",playback,"mediaTimeMs",position);
    }

    private static void waitUntil(long origin,int millis) throws InterruptedException {
        long remaining=origin+TimeUnit.MILLISECONDS.toNanos(millis)-System.nanoTime();
        if (remaining>0) TimeUnit.NANOSECONDS.sleep(remaining);
    }
}
