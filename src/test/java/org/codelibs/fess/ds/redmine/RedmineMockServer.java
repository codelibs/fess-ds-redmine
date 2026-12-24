/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.redmine;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import com.sun.net.httpserver.HttpServer;

/**
 * A local HTTP server standing in for the Redmine REST API, answering with the shapes of Redmine 6.1.
 * A route is a path, plus {@code ?project_id=N} for an issue listing and {@code ?offset=N} for a later
 * page. Each route answers its queued responses in order and repeats the last one.
 */
public class RedmineMockServer {

    /** One canned response. */
    public record Response(int status, String body, Map<String, String> headers) {
    }

    /** One received request. */
    public record Request(String path, String query, String apiKey) {
    }

    private final Map<String, Deque<Response>> routes = new HashMap<>();

    private final List<Request> requests = new ArrayList<>();

    private HttpServer server;

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            final String path = exchange.getRequestURI().getRawPath();
            final String query = exchange.getRequestURI().getRawQuery();
            final Response response;
            synchronized (this) {
                requests.add(new Request(path, query, exchange.getRequestHeaders().getFirst("X-Redmine-API-Key")));
                final List<String> keys = new ArrayList<>();
                if (query != null) {
                    for (final String param : query.split("&")) {
                        if (param.startsWith("project_id=") || param.startsWith("offset=") && !"offset=0".equals(param)) {
                            keys.add(param);
                        }
                    }
                }
                final Deque<Response> queue = routes.get(keys.isEmpty() ? path : path + "?" + String.join("&", keys));
                if (queue == null) {
                    response = new Response(404, "", Map.of());
                } else {
                    response = queue.size() > 1 ? queue.poll() : queue.peek();
                }
            }
            response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            final byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Replaces the responses of a route. */
    public synchronized void on(final String route, final Response... responses) {
        routes.put(route, new ArrayDeque<>(Arrays.asList(responses)));
    }

    public void json(final String route, final String body) {
        on(route, ok(body));
    }

    public static Response ok(final String body) {
        return new Response(200, body, Map.of());
    }

    public static Response status(final int status, final Map<String, String> headers) {
        return new Response(status, "", headers);
    }

    public synchronized List<Request> requests() {
        return new ArrayList<>(requests);
    }

    public int count(final String path) {
        return (int) requests().stream().filter(r -> r.path().equals(path)).count();
    }

    // ===== Redmine shaped JSON =====

    public static String page(final String field, final int total, final String... items) {
        return "{\"" + field + "\":[" + String.join(",", items) + "],\"total_count\":" + total + ",\"offset\":0,\"limit\":100}";
    }

    public static String list(final String field, final String... items) {
        return page(field, items.length, items);
    }

    public static String project(final int id, final String identifier, final boolean isPublic, final String... modules) {
        return "{\"id\":" + id + ",\"name\":\"Project " + identifier + "\",\"identifier\":\"" + identifier
                + "\",\"status\":1,\"is_public\":" + isPublic + ",\"inherit_members\":false,\"enabled_modules\":["
                + Arrays.stream(modules).map(m -> "{\"id\":1,\"name\":\"" + m + "\"}").collect(Collectors.joining(",")) + "]}";
    }

    public static String user(final int id, final String login) {
        return "{\"id\":" + id + ",\"login\":\"" + login + "\",\"admin\":false,\"firstname\":\"" + login
                + "\",\"lastname\":\"Test\",\"mail\":\"" + login + "@Example.com\",\"status\":1}";
    }

    public static String group(final int id, final long... users) {
        return "{\"group\":{\"id\":" + id + ",\"name\":\"group" + id + "\",\"users\":["
                + LongStream.of(users).mapToObj(u -> "{\"id\":" + u + ",\"name\":\"u\"}").collect(Collectors.joining(",")) + "]}}";
    }

    /** A membership; {@code principal} is {@code user}, {@code group} or {@code group_non_member}. */
    public static String member(final String principal, final int id, final int... roles) {
        return "{\"id\":1,\"project\":{\"id\":1,\"name\":\"p\"},\"" + principal + "\":{\"id\":" + id + ",\"name\":\"n\"},\"roles\":["
                + Arrays.stream(roles).mapToObj(r -> "{\"id\":" + r + ",\"name\":\"r\"}").collect(Collectors.joining(",")) + "]}";
    }

    public static String role(final int id, final String visibility, final String... permissions) {
        return "{\"role\":{\"id\":" + id + ",\"name\":\"role" + id + "\",\"assignable\":true,"
                + (visibility == null ? "" : "\"issues_visibility\":\"" + visibility + "\",") + "\"permissions\":["
                + Arrays.stream(permissions).map(p -> "\"" + p + "\"").collect(Collectors.joining(",")) + "]}}";
    }

    public static String journal(final String notes, final Boolean privateNotes) {
        return "{\"id\":1,\"user\":{\"id\":1,\"name\":\"Admin\"},\"notes\":\"" + notes + "\",\"created_on\":\"2026-01-02T00:00:00Z\","
                + (privateNotes == null ? "" : "\"private_notes\":" + privateNotes + ",") + "\"details\":[]}";
    }

    /** An issue of a listing; {@code assignee} 0 means none. */
    public static String issue(final int id, final int projectId, final int author, final int assignee, final Boolean isPrivate) {
        return "{\"id\":" + id + ",\"project\":{\"id\":" + projectId + ",\"name\":\"p\"},\"tracker\":{\"id\":1,\"name\":\"Bug\"},"
                + "\"status\":{\"id\":1,\"name\":\"New\",\"is_closed\":false},\"author\":{\"id\":" + author + ",\"name\":\"Author Name\"},"
                + (assignee == 0 ? "" : "\"assigned_to\":{\"id\":" + assignee + ",\"name\":\"n\"},") + "\"subject\":\"subject " + id
                + "\",\"description\":\"description " + id + "\"," + (isPrivate == null ? "" : "\"is_private\":" + isPrivate + ",")
                + "\"created_on\":\"2026-01-01T00:00:00Z\",\"updated_on\":\"2026-01-02T00:00:00Z\"}";
    }

    /** The issue as {@code /issues/:id.json?include=journals} returns it. */
    public static String detail(final String issue, final String... journals) {
        return "{\"issue\":" + issue.substring(0, issue.length() - 1) + ",\"journals\":[" + String.join(",", journals) + "]}}";
    }

    public static String wikiIndex(final String... titles) {
        return "{\"wiki_pages\":["
                + Arrays.stream(titles).map(t -> "{\"title\":\"" + t + "\",\"version\":1}").collect(Collectors.joining(",")) + "]}";
    }

    public static String wikiPage(final String title, final String text) {
        return "{\"wiki_page\":{\"title\":\"" + title + "\",\"text\":\"" + text + "\",\"version\":1,"
                + "\"author\":{\"id\":1,\"name\":\"Admin\"},\"created_on\":\"2026-01-01T00:00:00Z\",\"updated_on\":\"2026-01-02T00:00:00Z\"}}";
    }
}
