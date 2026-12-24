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
import java.io.InputStream;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.codelibs.core.lang.StringUtil;
import org.codelibs.curl.Curl;
import org.codelibs.curl.CurlException;
import org.codelibs.curl.CurlRequest;
import org.codelibs.curl.CurlResponse;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A client of the Redmine REST API: authentication with an API key, paging and retries. Every failure
 * is a {@link DataStoreException}.
 */
public class RedmineClient {

    /** The URL of Redmine, including the sub path if it has one. */
    protected static final String URL_PARAM = "url";
    /** The API key of an administrator. */
    protected static final String API_KEY_PARAM = "api_key";
    /** How often a failed request is repeated. */
    protected static final String MAX_RETRY_COUNT_PARAM = "max_retry_count";
    /** The connection timeout in milliseconds. */
    protected static final String CONNECTION_TIMEOUT_PARAM = "connection_timeout";
    /** The read timeout in milliseconds. */
    protected static final String READ_TIMEOUT_PARAM = "read_timeout";

    private static final int PAGE_SIZE = 100;

    private static final long MAX_RETRY_WAIT_MILLIS = 600_000L;

    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final String url;
    private final String apiKey;
    private final int maxRetryCount;
    private final int connectionTimeout;
    private final int readTimeout;

    private BooleanSupplier alive = () -> true;

    /**
     * Creates a client from the data store parameters. No request is sent.
     *
     * @param paramMap the parameters
     */
    public RedmineClient(final DataStoreParams paramMap) {
        url = paramMap.getAsString(URL_PARAM, StringUtil.EMPTY).trim().replaceAll("/+$", "");
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new DataStoreException(URL_PARAM + " must be the http or https URL of Redmine.");
        }
        apiKey = paramMap.getAsString(API_KEY_PARAM, StringUtil.EMPTY).trim();
        if (apiKey.isEmpty()) {
            throw new DataStoreException(API_KEY_PARAM + " is required.");
        }
        maxRetryCount = getNumber(paramMap, MAX_RETRY_COUNT_PARAM, 3);
        connectionTimeout = getNumber(paramMap, CONNECTION_TIMEOUT_PARAM, 10000);
        readTimeout = getNumber(paramMap, READ_TIMEOUT_PARAM, 30000);
    }

    /**
     * Sets the check which ends a wait when the crawl is stopped.
     *
     * @param alive returns {@code false} once the crawl is stopped
     */
    public void setAlive(final BooleanSupplier alive) {
        this.alive = alive;
    }

    /**
     * Returns the URL of Redmine.
     *
     * @return the URL without a trailing slash
     */
    public String getUrl() {
        return url;
    }

    /**
     * Reads every item of a paged listing.
     *
     * @param path the path below the URL, with its query
     * @param field the field holding the items
     * @param consumer receives each item
     */
    public void forEach(final String path, final String field, final Consumer<JsonNode> consumer) {
        final String base = path + (path.indexOf('?') < 0 ? "?" : "&") + "limit=" + PAGE_SIZE + "&offset=";
        int offset = 0;
        while (true) {
            final JsonNode body = get(base + offset);
            final JsonNode items = body.path(field);
            final JsonNode total = body.path("total_count");
            // without the total, a part of the listing could pass for the whole
            if (!items.isArray() || !total.isIntegralNumber()) {
                throw new RedmineApiException(0, "Redmine did not return a list for " + toName(path) + ".", null);
            }
            items.forEach(consumer);
            offset += items.size();
            if (items.isEmpty() || offset >= total.asInt()) {
                return;
            }
        }
    }

    /**
     * Gets one resource.
     *
     * @param path the path below the URL
     * @return the response
     */
    public JsonNode get(final String path) {
        int retries = 0;
        while (true) {
            final CurlRequest request = Curl.get(url + path)
                    .header("X-Redmine-API-Key", apiKey)
                    .header("Accept", "application/json")
                    .header("User-Agent", "fess-ds-redmine")
                    .timeout(connectionTimeout, readTimeout);
            // a redirect would carry the key to wherever it points
            request.onConnect((req, con) -> con.setInstanceFollowRedirects(false));
            int status = 0;
            long retryAfter = 0;
            Throwable cause = null;
            try (CurlResponse response = request.execute()) {
                status = response.getHttpStatusCode();
                if (status >= 200 && status < 300) {
                    try (InputStream in = response.getContentAsStream()) {
                        return objectMapper.readTree(in);
                    }
                }
                if (status != 429 && status < 500) {
                    throw new RedmineApiException(status, "Redmine returned HTTP " + status + " for " + toName(path) + ".", null);
                }
                final String value = response.getHeaderValue("retry-after");
                if (value != null && value.matches("\\d{1,9}")) {
                    retryAfter = Math.min(Long.parseLong(value) * 1000L, MAX_RETRY_WAIT_MILLIS);
                }
            } catch (final CurlException | IOException e) {
                cause = e;
            }
            if (retries >= maxRetryCount) {
                throw new RedmineApiException(status, "Failed to access " + toName(path)
                        + (cause == null ? ": HTTP " + status : " (" + cause.getClass().getSimpleName() + ")") + ".", cause);
            }
            sleep(retryAfter > 0 ? retryAfter : 1000L << Math.min(retries, 6));
            if (!alive.getAsBoolean()) {
                throw new DataStoreException("The crawl was stopped.");
            }
            retries++;
        }
    }

    /**
     * Sleeps, waking early when the crawl is stopped.
     *
     * @param millis how long to sleep
     */
    protected void sleep(final long millis) {
        final long end = System.currentTimeMillis() + millis;
        long remaining = millis;
        while (remaining > 0 && alive.getAsBoolean()) {
            try {
                Thread.sleep(Math.min(remaining, 1000L));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DataStoreException("Interrupted while waiting for Redmine.", e);
            }
            remaining = end - System.currentTimeMillis();
        }
    }

    private static String toName(final String path) {
        final int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    private static int getNumber(final DataStoreParams paramMap, final String name, final int defaultValue) {
        final String value = paramMap.getAsString(name, StringUtil.EMPTY).trim();
        if (value.isEmpty()) {
            return defaultValue;
        }
        if (!value.matches("\\d{1,9}")) {
            throw new DataStoreException(name + " is not a number: " + value);
        }
        return Integer.parseInt(value);
    }
}
