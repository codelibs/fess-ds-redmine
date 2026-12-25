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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.fess.Constants;
import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.crawler.exception.CrawlingAccessException;
import org.codelibs.fess.ds.AbstractDataStore;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreCrawlingException;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsAction;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsKeyObject;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Indexes the issues and wiki pages of Redmine projects. The users who may see them are offered to the
 * crawl script as {@code redmine.roles}.
 *
 * <p>
 * Every run is a full crawl. When anything cannot be read, {@code storeData} throws, so Fess keeps the
 * documents of the previous crawls instead of removing what was not read.
 * </p>
 */
public class RedmineDataStore extends AbstractDataStore {

    private static final Logger logger = LogManager.getLogger(RedmineDataStore.class);

    /** Comma-separated project identifiers; empty means every project. */
    protected static final String PROJECTS_PARAM = "projects";
    /** Which of {@code issues} and {@code wiki} are indexed. */
    protected static final String CONTENT_PARAM = "content";
    /** What a user of Fess is called: {@code login} or {@code mail}. */
    protected static final String USER_NAME_PARAM = "user_name";
    /** Permissions added to every document. */
    protected static final String DEFAULT_PERMISSIONS_PARAM = "default_permissions";
    /** Permissions added to the documents of public projects which every visitor may see. */
    protected static final String PUBLIC_PERMISSIONS_PARAM = "public_permissions";

    private static final String KEEP_EXPIRES_DOCS_PARAM = "keep_expires_docs";

    /** The script value which holds the roles; the members are looked up only when a script refers to it. */
    private static final String ROLES_VALUE = "redmine.roles";

    private static final String TYPE_ISSUE = "issue";
    private static final String TYPE_WIKI = "wiki";

    /**
     * Default constructor.
     */
    public RedmineDataStore() {
        super();
    }

    @Override
    protected String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public void store(final DataConfig config, final IndexUpdateCallback callback, final DataStoreParams initParamMap) {
        // The roles are part of the document ID, so a revoked user would keep the old documents until they expire.
        if (usesRoles(config.getHandlerScriptMap()) && !config.getHandlerParameterMap().containsKey(KEEP_EXPIRES_DOCS_PARAM)) {
            initParamMap.put(KEEP_EXPIRES_DOCS_PARAM, Constants.FALSE);
        }
        super.store(config, callback, initParamMap);
    }

    /** The settings of one crawl. */
    private record Settings(boolean issues, boolean wiki, boolean useRoles, RedmineReaders.UserName userName, List<String> defaultRoles,
            List<String> publicRoles, List<String> projects) {
    }

    /** What storing a document needs. */
    private record Crawl(DataConfig dataConfig, IndexUpdateCallback callback, DataStoreParams paramMap, Map<String, String> scriptMap,
            Map<String, Object> defaultDataMap, RedmineClient client, Settings settings, RedmineReaders readers, List<String> unindexed) {
    }

    /** A project being crawled. */
    private record Project(long id, String identifier, boolean isPublic, RedmineReaders.ProjectReaders readers) {
    }

    @Override
    protected void storeData(final DataConfig dataConfig, final IndexUpdateCallback callback, final DataStoreParams paramMap,
            final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
        final Settings settings = readSettings(paramMap, usesRoles(scriptMap));
        if (settings.useRoles()) {
            warnIfGuestRoles(settings, defaultDataMap);
        }
        final RedmineClient client = createClient(paramMap);
        client.setAlive(() -> alive);

        final Map<String, JsonNode> projects = new LinkedHashMap<>();
        // closed projects can still be read, but are listed only on request
        client.forEach("/projects.json?status=1%7C5&include=enabled_modules", "projects",
                project -> projects.put(project.path("identifier").asText(), project));
        if (projects.isEmpty()) {
            throw new DataStoreException("Redmine lists no project for this API key.");
        }
        final Crawl crawl = new Crawl(dataConfig, callback, paramMap, scriptMap, defaultDataMap, client, settings,
                settings.useRoles() ? new RedmineReaders(client, settings.userName()) : null, new ArrayList<>());

        final List<String> failed = new ArrayList<>();
        for (final String identifier : settings.projects().isEmpty() ? List.copyOf(projects.keySet()) : settings.projects()) {
            checkAlive();
            try {
                final JsonNode project = projects.get(identifier);
                if (project == null) {
                    throw new DataStoreException("Redmine lists no such project; it may be archived or deleted.");
                }
                crawlProject(crawl, project);
            } catch (final DataStoreException e) {
                checkAlive();
                logger.warn("Failed to crawl the Redmine project {}.", identifier, e);
                ComponentUtil.getComponent(FailureUrlService.class)
                        .store(dataConfig, e.getClass().getCanonicalName(), client.getUrl() + "/projects/" + identifier, e);
                failed.add(identifier + " (" + e.getMessage() + ")");
            }
        }
        if (!failed.isEmpty()) {
            // returning normally would let Fess remove the documents which were not read
            throw new DataStoreException("Failed to crawl " + String.join(", ", failed));
        }
        if (!crawl.unindexed().isEmpty()) {
            // and their previous copies with them
            throw new DataStoreException(
                    crawl.unindexed().size() + " documents could not be indexed, for example " + crawl.unindexed().get(0));
        }
    }

    /**
     * Creates the Redmine client.
     *
     * @param paramMap the parameters
     * @return the client
     */
    protected RedmineClient createClient(final DataStoreParams paramMap) {
        return new RedmineClient(paramMap);
    }

    private static boolean usesRoles(final Map<String, String> scriptMap) {
        return scriptMap.values().stream().anyMatch(value -> value != null && value.contains(ROLES_VALUE));
    }

    private static void warnIfGuestRoles(final Settings settings, final Map<String, Object> defaultDataMap) {
        final Set<String> guestRoles = new LinkedHashSet<>(settings.defaultRoles());
        guestRoles.addAll(getConfigRoles(defaultDataMap));
        guestRoles.retainAll(ComponentUtil.getFessConfig().getSearchGuestRoleList());
        if (!guestRoles.isEmpty()) {
            logger.warn("{} holds the guest role(s) {}, so anonymous searches find every document. Remove "
                    + "{role}guest from the Permissions of the crawl config (and from {}) to restrict the documents to the members "
                    + "of their project.", ROLES_VALUE, guestRoles, DEFAULT_PERMISSIONS_PARAM);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> getConfigRoles(final Map<String, Object> defaultDataMap) {
        return defaultDataMap.get(ComponentUtil.getFessConfig().getIndexFieldRole()) instanceof final List<?> roles ? (List<String>) roles
                : List.of();
    }

    private void checkAlive() {
        if (!alive) {
            throw new DataStoreException("The Redmine crawl was stopped.");
        }
    }

    private void crawlProject(final Crawl crawl, final JsonNode node) {
        final JsonNode enabled = node.path("enabled_modules");
        if (!enabled.isArray()) {
            throw new DataStoreException("Redmine did not return the enabled modules of the project.");
        }
        final Set<String> modules = new LinkedHashSet<>();
        enabled.forEach(module -> modules.add(module.path("name").asText()));
        final boolean issues = crawl.settings().issues() && modules.contains("issue_tracking");
        final boolean wiki = crawl.settings().wiki() && modules.contains("wiki");
        if (!issues && !wiki) {
            return;
        }
        final long id = node.path("id").asLong();
        final String identifier = node.path("identifier").asText();
        // first, so that no document is stored when the readers are unknown
        final Project project = new Project(id, identifier, node.path("is_public").asBoolean(false),
                crawl.settings().useRoles() ? crawl.readers().of(id) : null);
        logger.info("Crawling the Redmine project {}.", identifier);
        if (issues) {
            // the listing of a project holds the issues of its subprojects unless they are excluded
            crawl.client().forEach("/issues.json?project_id=" + id + "&subproject_id=%21*&status_id=*&sort=id", "issues", item -> {
                checkAlive();
                if (item.path("project").path("id").asLong() == id) {
                    crawlIssue(crawl, project, item.path("id").asLong());
                }
            });
        }
        if (wiki) {
            crawlWiki(crawl, project);
        }
    }

    private void crawlIssue(final Crawl crawl, final Project project, final long id) {
        final JsonNode issue = crawl.client().get("/issues/" + id + ".json?include=journals").path("issue");
        final JsonNode isPrivate = issue.path("is_private");
        final JsonNode journals = issue.path("journals");
        if (!isPrivate.isBoolean() || !journals.isArray()) {
            throw new DataStoreException("Redmine did not say whether the issue " + id + " is private, or did not return its journals.");
        }
        // it may have been moved since it was listed
        if (issue.path("project").path("id").asLong() != project.id()) {
            return;
        }
        final List<String> sections = new ArrayList<>();
        sections.add(issue.path("description").asText(""));
        for (final JsonNode journal : journals) {
            final JsonNode privateNotes = journal.path("private_notes");
            if (!privateNotes.isBoolean()) {
                throw new DataStoreException("Redmine did not say whether a note of the issue " + id + " is private.");
            }
            if (!privateNotes.asBoolean()) {
                sections.add(journal.path("notes").asText(""));
            }
        }
        final Map<String, Object> fields = newFields(project, TYPE_ISSUE, crawl.client().getUrl() + "/issues/" + id, issue);
        fields.put("number", id);
        fields.put("title", issue.path("subject").asText(""));
        fields.put("content", sections.stream().filter(section -> !section.isBlank()).collect(Collectors.joining("\n\n")));
        fields.put("tracker", issue.path("tracker").path("name").asText(""));
        fields.put("state", issue.path("status").path("name").asText(""));

        final List<String> roles = crawl.settings().useRoles()
                ? complete(crawl, project,
                        project.readers()
                                .getIssueRoles(isPrivate.asBoolean(), issue.path("author").path("id").asLong(),
                                        issue.path("assigned_to").path("id").asLong()),
                        isPrivate.asBoolean())
                : List.of();
        store(crawl, fields, roles);
    }

    private void crawlWiki(final Crawl crawl, final Project project) {
        final String path = "/projects/" + project.identifier() + "/wiki/";
        final JsonNode index;
        try {
            index = crawl.client().get(path + "index.json").path("wiki_pages");
        } catch (final RedmineApiException e) {
            // the module is enabled, but the project has no wiki
            if (e.getStatus() == 404) {
                return;
            }
            throw e;
        }
        if (!index.isArray()) {
            throw new DataStoreException("Redmine did not return the wiki pages of " + project.identifier() + ".");
        }
        final List<String> roles =
                crawl.settings().useRoles() ? complete(crawl, project, project.readers().getWikiRoles(), false) : List.of();
        for (final JsonNode entry : index) {
            checkAlive();
            final String title = entry.path("title").asText();
            final String encoded = encode(title);
            final JsonNode page = crawl.client().get(path + encoded + ".json").path("wiki_page");
            if (!page.path("text").isTextual()) {
                throw new DataStoreException("Redmine did not return the text of a wiki page of " + project.identifier() + ".");
            }
            final Map<String, Object> fields = newFields(project, TYPE_WIKI, crawl.client().getUrl() + path + encoded, page);
            fields.put("title", page.path("title").asText(title));
            fields.put("content", page.path("text").asText());
            store(crawl, fields, roles);
        }
    }

    /** Adds the configured permissions to the roles from Redmine. */
    private static List<String> complete(final Crawl crawl, final Project project, final List<String> readers, final boolean isPrivate) {
        final Set<String> roles = new LinkedHashSet<>(readers);
        roles.addAll(crawl.settings().defaultRoles());
        roles.addAll(getConfigRoles(crawl.defaultDataMap()));
        // a project can give non-members and anonymous users other roles than the usual ones
        if (project.isPublic() && !isPrivate && !project.readers().hasBuiltinGroup()) {
            roles.addAll(crawl.settings().publicRoles());
        }
        return List.copyOf(roles);
    }

    private static Map<String, Object> newFields(final Project project, final String type, final String url, final JsonNode node) {
        final Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("type", type);
        fields.put("project", project.identifier());
        fields.put("url", url);
        fields.put("author", node.path("author").path("name").asText(""));
        fields.put("created", toDate(node.path("created_on").asText(null)));
        fields.put("updated", toDate(node.path("updated_on").asText(null)));
        return fields;
    }

    private void store(final Crawl crawl, final Map<String, Object> fields, final List<String> roles) {
        final CrawlerStatsHelper crawlerStatsHelper = ComponentUtil.getCrawlerStatsHelper();
        final String url = (String) fields.get("url");
        final StatsKeyObject statsKey = new StatsKeyObject(url);
        final Map<String, Object> dataMap = new HashMap<>(crawl.defaultDataMap());
        try {
            crawlerStatsHelper.begin(statsKey);
            if (crawl.settings().useRoles()) {
                fields.put("roles", new ArrayList<>(roles));
            }
            final Map<String, Object> resultMap = new LinkedHashMap<>(crawl.paramMap().asMap());
            resultMap.computeIfPresent(RedmineClient.API_KEY_PARAM, (k, v) -> null);
            resultMap.put("redmine", fields);
            crawlerStatsHelper.record(statsKey, StatsAction.PREPARED);

            final String scriptType = getScriptType(crawl.paramMap());
            for (final Map.Entry<String, String> entry : crawl.scriptMap().entrySet()) {
                final Object value = convertValue(scriptType, entry.getValue(), resultMap);
                if (value != null) {
                    dataMap.put(entry.getKey(), value);
                }
            }
            crawlerStatsHelper.record(statsKey, StatsAction.EVALUATED);
            crawl.callback().store(crawl.paramMap(), dataMap);
            crawlerStatsHelper.record(statsKey, StatsAction.FINISHED);
        } catch (final CrawlingAccessException e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            final Throwable cause = e instanceof DataStoreCrawlingException && e.getCause() != null ? e.getCause() : e;
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), cause.getClass().getCanonicalName(), url, cause);
            crawlerStatsHelper.record(statsKey, StatsAction.ACCESS_EXCEPTION);
        } catch (final DataStoreException e) {
            throw e;
        } catch (final Exception e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), e.getClass().getCanonicalName(), url, e);
            crawlerStatsHelper.record(statsKey, StatsAction.EXCEPTION);
        } finally {
            crawlerStatsHelper.done(statsKey);
        }
        final long readInterval = getReadInterval(crawl.paramMap());
        if (readInterval > 0) {
            sleep(readInterval);
        }
    }

    private Settings readSettings(final DataStoreParams paramMap, final boolean useRoles) {
        final List<String> content = split(paramMap.getAsString(CONTENT_PARAM, "issues,wiki"));
        if (content.isEmpty() || !List.of("issues", "wiki").containsAll(content)) {
            throw new DataStoreException(CONTENT_PARAM + " accepts issues and wiki.");
        }
        final List<String> projects = split(paramMap.getAsString(PROJECTS_PARAM));
        for (final String project : projects) {
            if (!project.matches("[a-z0-9_-]+")) {
                throw new DataStoreException(PROJECTS_PARAM + " takes project identifiers: " + project);
            }
        }
        RedmineReaders.UserName userName = null;
        if (useRoles) {
            final String value = paramMap.getAsString(USER_NAME_PARAM, StringUtil.EMPTY).trim();
            userName = Arrays.stream(RedmineReaders.UserName.values())
                    .filter(v -> v.name().equalsIgnoreCase(value))
                    .findFirst()
                    .orElseThrow(() -> new DataStoreException(USER_NAME_PARAM + " is required when a script uses " + ROLES_VALUE
                            + ": login or mail, whichever names your Fess users."));
        }
        return new Settings(content.contains("issues"), content.contains("wiki"), useRoles, userName,
                toRoles(paramMap, DEFAULT_PERMISSIONS_PARAM), toRoles(paramMap, PUBLIC_PERMISSIONS_PARAM), projects);
    }

    private static List<String> toRoles(final DataStoreParams paramMap, final String name) {
        final PermissionHelper permissionHelper = ComponentUtil.getPermissionHelper();
        return split(paramMap.getAsString(name)).stream().map(permission -> {
            final String role = permissionHelper.encode(permission);
            if (StringUtil.isBlank(role)) {
                throw new DataStoreException(name + " has an entry which is not a permission: " + permission);
            }
            return role;
        }).toList();
    }

    private static List<String> split(final String value) {
        if (StringUtil.isBlank(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(StringUtil::isNotBlank).distinct().toList();
    }

    private static Date toDate(final String value) {
        if (value == null) {
            return null;
        }
        try {
            return Date.from(Instant.parse(value));
        } catch (final DateTimeParseException e) {
            logger.debug("Not a timestamp: {}", value, e);
            return null;
        }
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
