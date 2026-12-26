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

import static org.codelibs.fess.ds.redmine.RedmineMockServer.detail;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.group;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.issue;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.journal;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.list;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.member;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.ok;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.page;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.project;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.role;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.status;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.user;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.wikiIndex;
import static org.codelibs.fess.ds.redmine.RedmineMockServer.wikiPage;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlingInfoHelper;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.opensearch.config.exentity.CrawlingConfig;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.opensearch.config.exentity.FailureUrl;
import org.codelibs.fess.script.ScriptEngineFactory;
import org.codelibs.fess.util.ComponentUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

public class RedmineDataStoreTest extends UnitDsTestCase {

    private static final String ROLE = "role";

    private static final String KEY = "test-key";

    private static final String[] BOTH = { "issue_tracking", "wiki" };

    // users
    private static final int ALICE = 11;
    private static final int BOB = 12;
    private static final int DAVE = 13;
    private static final int EVE = 14;
    private static final int GINA = 15;
    private static final int LOCKED = 16;
    private static final int IVAN = 17;
    // groups
    private static final int DEVS = 30;
    // roles
    private static final int ALL = 1;
    private static final int DEFAULT = 2;
    private static final int OWN = 3;
    private static final int WIKI_ONLY = 4;

    private RedmineMockServer server;

    private RedmineDataStore dataStore;

    private final List<String> failures = new ArrayList<>();

    private final List<Long> sleeps = new ArrayList<>();

    private final TestIndexUpdateCallback callback = new TestIndexUpdateCallback();

    @Override
    public void setUp(final TestInfo testInfo) throws Exception {
        super.setUp(testInfo);
        server = new RedmineMockServer();
        server.start();

        final SystemHelper helper = new SystemHelper();
        ComponentUtil.register(helper, "systemHelper");
        ComponentUtil.register(new PermissionHelper() {
            {
                this.systemHelper = helper;
            }
        }, "permissionHelper");
        final CrawlerStatsHelper crawlerStatsHelper = new CrawlerStatsHelper();
        crawlerStatsHelper.init();
        ComponentUtil.register(crawlerStatsHelper, "crawlerStatsHelper");
        ComponentUtil.register(new CrawlingInfoHelper() {
            @Override
            public Date getDocumentExpires(final CrawlingConfig config) {
                return null;
            }
        }, "crawlingInfoHelper");
        ComponentUtil.register(new FailureUrlService() {
            @Override
            public FailureUrl store(final CrawlingConfig crawlingConfig, final String errorName, final String url, final Throwable e) {
                failures.add(url);
                return null;
            }
        }, FailureUrlService.class.getCanonicalName());
        final ScriptEngineFactory scriptEngineFactory = new ScriptEngineFactory();
        scriptEngineFactory.add("groovy", (template, resultMap) -> {
            if ("boom".equals(template)) {
                throw new IllegalStateException("the script failed");
            }
            Object value = resultMap;
            for (final String part : template.split("\\.")) {
                if (!(value instanceof Map)) {
                    return null;
                }
                value = ((Map<?, ?>) value).get(part);
            }
            return value;
        });
        ComponentUtil.register(scriptEngineFactory, "scriptEngineFactory");

        dataStore = new RedmineDataStore() {
            @Override
            protected RedmineClient createClient(final DataStoreParams paramMap) {
                return new RedmineClient(paramMap) {
                    @Override
                    protected void sleep(final long millis) {
                        sleeps.add(millis);
                    }
                };
            }
        };
    }

    @Override
    protected void tearDown(final TestInfo testInfo) throws Exception {
        try {
            server.stop();
        } finally {
            super.tearDown(testInfo);
        }
    }

    // ===== helpers =====

    private DataStoreParams params(final String... keyValues) {
        final DataStoreParams paramMap = new DataStoreParams();
        paramMap.put("url", server.url());
        paramMap.put("api_key", KEY);
        paramMap.put("user_name", "login");
        for (int i = 0; i < keyValues.length; i += 2) {
            paramMap.put(keyValues[i], keyValues[i + 1]);
        }
        return paramMap;
    }

    private void crawl(final DataStoreParams paramMap) {
        crawl(paramMap, "redmine.roles", "Rconfig");
    }

    /** Crawls with a {@code role} script, or without one when it is null, and with a Permissions field. */
    private void crawl(final DataStoreParams paramMap, final String roleScript, final String... permissions) {
        final Map<String, String> scriptMap = new LinkedHashMap<>();
        if (roleScript != null) {
            scriptMap.put(ROLE, roleScript);
        }
        scriptMap.put("url", "redmine.url");
        scriptMap.put("title", "redmine.title");
        scriptMap.put("content", "redmine.content");
        scriptMap.put("type", "redmine.type");
        scriptMap.put("secret", "api_key");
        final Map<String, Object> defaultDataMap = new HashMap<>();
        defaultDataMap.put(ROLE, List.of(permissions));
        dataStore.storeData(new DataConfig(), callback, paramMap, scriptMap, defaultDataMap);
    }

    private String fails(final DataStoreParams paramMap) {
        return org.junit.jupiter.api.Assertions.assertThrows(DataStoreException.class, () -> crawl(paramMap)).getMessage();
    }

    private Map<String, Object> doc(final String urlSuffix) {
        return callback.getDataMaps()
                .stream()
                .filter(m -> m.get("url").toString().endsWith(urlSuffix))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no document " + urlSuffix + " in " + callback.getDataMaps()));
    }

    @SuppressWarnings("unchecked")
    private List<String> roles(final String urlSuffix) {
        return ((List<String>) doc(urlSuffix).get(ROLE)).stream().sorted().toList();
    }

    /** One private project, one issue, one wiki page. */
    private void defaultRoutes() {
        server.json("/projects.json", list("projects", project(1, "app", false, BOTH)));
        server.json("/users.json", list("users", user(ALICE, "alice"), user(BOB, "bob"), user(DAVE, "dave"), user(EVE, "eve"),
                user(GINA, "gina"), user(IVAN, "ivan")));
        server.json("/groups.json", "{\"groups\":[{\"id\":" + DEVS + ",\"name\":\"devs\"}]}");
        server.json("/groups/" + DEVS + ".json", group(DEVS, EVE, LOCKED));
        server.json("/roles/" + ALL + ".json", role(ALL, "all", "view_issues", "view_wiki_pages"));
        server.json("/roles/" + DEFAULT + ".json", role(DEFAULT, "default", "view_issues", "view_wiki_pages"));
        server.json("/roles/" + OWN + ".json", role(OWN, "own", "view_issues", "view_wiki_pages"));
        server.json("/roles/" + WIKI_ONLY + ".json", role(WIKI_ONLY, "default", "view_wiki_pages"));
        members(member("user", ALICE, DEFAULT), member("user", BOB, OWN), member("user", DAVE, ALL), member("group", DEVS, DEFAULT),
                member("user", LOCKED, ALL), member("user", IVAN, WIKI_ONLY));
        issues(issue(1, 1, DAVE, 0, false));
        server.json("/projects/app/wiki/index.json", wikiIndex("Wiki"));
        server.json("/projects/app/wiki/Wiki.json", wikiPage("Wiki", "wiki text"));
    }

    private void members(final String... members) {
        server.json("/projects/1/memberships.json", list("memberships", members));
    }

    private void issues(final String... issues) {
        server.json("/issues.json?project_id=1", list("issues", issues));
        for (final String issue : issues) {
            server.json("/issues/" + issue.substring(6, issue.indexOf(',')) + ".json", detail(issue));
        }
    }

    // ===== documents =====

    @Test
    public void test_indexesIssuesAndWikiPages() {
        defaultRoutes();
        server.json("/issues/1.json",
                detail(issue(1, 1, DAVE, 0, false), journal("public note", false), journal("hidden note", true), journal("", false)));

        crawl(params());

        assertEquals(2, callback.size());
        assertEquals("subject 1", doc("/issues/1").get("title"));
        assertEquals("description 1\n\npublic note", doc("/issues/1").get("content"));
        assertEquals("issue", doc("/issues/1").get("type"));
        assertEquals(server.url() + "/issues/1", doc("/issues/1").get("url"));
        assertEquals("Wiki", doc("/wiki/Wiki").get("title"));
        assertEquals("wiki text", doc("/wiki/Wiki").get("content"));
        assertEquals(server.url() + "/projects/app/wiki/Wiki", doc("/wiki/Wiki").get("url"));
        assertNull(doc("/issues/1").get("secret"));
        assertTrue(server.requests().stream().allMatch(r -> KEY.equals(r.apiKey())));
    }

    @Test
    public void test_wikiTitleIsEncoded() {
        defaultRoutes();
        server.json("/projects/app/wiki/index.json", wikiIndex("Caf\u00e9_(a)+b"));
        server.json("/projects/app/wiki/Caf%C3%A9_%28a%29%2Bb.json", wikiPage("x", "encoded"));

        crawl(params());

        assertEquals("encoded", doc("/wiki/Caf%C3%A9_%28a%29%2Bb").get("content"));
    }

    @Test
    public void test_listsClosedProjectsAndOnlyTheProjectsOwnIssues() {
        defaultRoutes();
        server.json("/issues.json?project_id=1", list("issues", issue(1, 1, DAVE, 0, false), issue(2, 9, DAVE, 0, false)));

        crawl(params());

        assertEquals(2, callback.size());
        assertEquals(0, server.count("/issues/2.json"));
        final String projects = server.requests().stream().filter(r -> r.path().equals("/projects.json")).findFirst().get().query();
        assertTrue(projects, projects.contains("status=1%7C5"));
        assertTrue(projects, projects.contains("include=enabled_modules"));
        final String listing = server.requests().stream().filter(r -> r.path().equals("/issues.json")).findFirst().get().query();
        assertTrue(listing, listing.contains("subproject_id=%21*"));
        assertTrue(listing, listing.contains("status_id=*"));
    }

    @Test
    public void test_pagesThroughAListing() {
        defaultRoutes();
        server.json("/issues.json?project_id=1", page("issues", 2, issue(1, 1, DAVE, 0, false)));
        server.json("/issues.json?project_id=1&offset=1", page("issues", 2, issue(2, 1, DAVE, 0, false)));
        server.json("/issues/2.json", detail(issue(2, 1, DAVE, 0, false)));

        crawl(params());

        assertEquals("subject 2", doc("/issues/2").get("title"));
    }

    @Test
    public void test_aListingWithoutATotalFails() {
        defaultRoutes();
        server.json("/issues.json?project_id=1", "{\"issues\":[]}");

        fails(params());
    }

    @Test
    public void test_readsOnlyEnabledModulesAndSelectedContent() {
        defaultRoutes();
        server.json("/projects.json", list("projects", project(1, "app", false, "wiki")));

        crawl(params());

        assertEquals(1, callback.size());
        assertEquals(0, server.count("/issues.json"));

        server.json("/projects.json", list("projects", project(1, "app", false, BOTH)));
        crawl(params("content", "issues"));

        assertEquals(1, server.count("/projects/app/wiki/index.json"));
        assertEquals(2, callback.size());
    }

    @Test
    public void test_aProjectWithoutAWikiIsNotAFailure() {
        defaultRoutes();
        server.on("/projects/app/wiki/index.json", status(404, Map.of()));

        crawl(params());

        assertEquals(1, callback.size());
    }

    // ===== permissions =====

    @Test
    public void test_readersFollowTheIssueVisibilityOfTheRoles() {
        defaultRoutes();
        issues(issue(1, 1, GINA, 0, false), issue(2, 1, GINA, 0, true), issue(3, 1, GINA, ALICE, true), issue(4, 1, BOB, 0, true),
                issue(5, 1, GINA, DEVS, true), issue(6, 1, IVAN, IVAN, true));

        crawl(params());

        // the locked user, the outsider author and the wiki-only member never appear
        assertEquals(List.of("1alice", "1dave", "1eve", "Rconfig"), roles("/issues/1"));
        assertEquals(List.of("1dave", "Rconfig"), roles("/issues/2"));
        assertEquals(List.of("1alice", "1dave", "Rconfig"), roles("/issues/3"));
        assertEquals(List.of("1bob", "1dave", "Rconfig"), roles("/issues/4"));
        assertEquals(List.of("1dave", "1eve", "Rconfig"), roles("/issues/5"));
        assertEquals(List.of("1dave", "Rconfig"), roles("/issues/6"));
        assertEquals(List.of("1alice", "1bob", "1dave", "1eve", "1ivan", "Rconfig"), roles("/wiki/Wiki"));
    }

    @Test
    public void test_aUsersRolesAreCombined() {
        defaultRoutes();
        members(member("user", ALICE, WIKI_ONLY, OWN), member("group", DEVS, OWN), member("user", EVE, ALL));
        issues(issue(1, 1, DAVE, 0, false), issue(2, 1, DAVE, ALICE, false));

        crawl(params());

        assertEquals(List.of("1eve", "Rconfig"), roles("/issues/1"));
        assertEquals(List.of("1alice", "1eve", "Rconfig"), roles("/issues/2"));
    }

    @Test
    public void test_userNameMail() {
        defaultRoutes();
        members(member("user", ALICE, ALL));

        crawl(params("user_name", "mail"));

        assertEquals(List.of("1alice@Example.com", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_namesKeepTheirCase() {
        defaultRoutes();
        server.json("/users.json", list("users", user(ALICE, "Alice.Smith")));
        server.json("/groups/" + DEVS + ".json", group(DEVS));
        members(member("user", ALICE, ALL));

        crawl(params("content", "issues"));
        assertEquals(List.of("1Alice.Smith", "Rconfig"), roles("/issues/1"));

        callback.getDataMaps().clear();
        crawl(params("user_name", "mail", "content", "issues"));
        assertEquals(List.of("1Alice.Smith@Example.com", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_userNameIsRequired() {
        defaultRoutes();

        assertTrue(fails(params("user_name", "")).contains("user_name"));
        assertTrue(fails(params("user_name", "name")).contains("user_name"));
    }

    @Test
    public void test_publicProject() {
        defaultRoutes();
        server.json("/projects.json", list("projects", project(1, "app", true, BOTH)));
        members(member("user", DAVE, ALL));
        issues(issue(1, 1, DAVE, 0, false), issue(2, 1, DAVE, 0, true));

        crawl(params("public_permissions", "{role}guest", "default_permissions", "{group}audit"));

        assertEquals(List.of("1dave", "2audit", "Rconfig", "Rguest"), roles("/issues/1"));
        assertEquals(List.of("1dave", "2audit", "Rconfig"), roles("/issues/2"));
        assertEquals(List.of("1dave", "2audit", "Rconfig", "Rguest"), roles("/wiki/Wiki"));
    }

    @Test
    public void test_publicPermissionsAreNotUsedByDefault() {
        defaultRoutes();
        server.json("/projects.json", list("projects", project(1, "app", true, BOTH)));
        members(member("user", DAVE, ALL));

        crawl(params());

        assertEquals(List.of("1dave", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_publicPermissionsSkipAProjectWithABuiltinGroupMember() {
        for (final String principal : List.of("group_non_member", "group_anonymous")) {
            defaultRoutes();
            server.json("/projects.json", list("projects", project(1, "app", true, BOTH)));
            members(member("user", DAVE, ALL), member(principal, 3, ALL));

            crawl(params("public_permissions", "{role}guest"));

            assertEquals(List.of("1dave", "Rconfig"), roles("/issues/1"));
            assertEquals(List.of("1dave", "Rconfig"), roles("/wiki/Wiki"));
        }
    }

    @Test
    public void test_aPrivateIssueWithoutReadersGetsOnlyTheOtherPermissions() {
        defaultRoutes();
        members(member("user", ALICE, OWN));
        issues(issue(1, 1, GINA, 0, true));

        crawl(params(), "redmine.roles");
        assertEquals(List.of(), roles("/issues/1"));

        callback.getDataMaps().clear();
        crawl(params());
        assertEquals(List.of("Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_withoutARoleReferenceOnlyThePermissionsFieldApplies() {
        defaultRoutes();
        server.json("/projects.json", list("projects", project(1, "app", true, BOTH)));

        crawl(params("user_name", "", "default_permissions", "{group}audit", "public_permissions", "{role}guest"), null, "Rconfig");

        assertEquals(List.of("Rconfig"), roles("/issues/1"));
        assertEquals(List.of("Rconfig"), roles("/wiki/Wiki"));
        assertEquals(0, server.count("/users.json"));
        assertEquals(0, server.count("/groups.json"));
        assertEquals(0, server.count("/projects/1/memberships.json"));
    }

    @Test
    public void test_thereIsNoSwitchBesideTheScript() {
        defaultRoutes();

        crawl(params("permission_sync", "false", "content", "issues"));

        assertEquals(List.of("1alice", "1dave", "1eve", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_guestInDefaultPermissionsIsWarnedAbout() {
        defaultRoutes();
        members(member("user", DAVE, ALL));

        final List<String> warnings = warnings(() -> crawl(params("default_permissions", "{role}guest")));

        assertEquals(List.of("1dave", "Rconfig", "Rguest"), roles("/issues/1"));
        assertEquals(warnings.toString(), 1, guestWarnings(warnings));
    }

    @Test
    public void test_guestInThePermissionsFieldIsWarnedAboutOncePerCrawl() {
        defaultRoutes();
        members(member("user", DAVE, ALL));

        final List<String> warnings = warnings(() -> crawl(params(), "redmine.roles", "Rguest"));

        assertEquals(List.of("1dave", "Rguest"), roles("/issues/1"));
        assertEquals(warnings.toString(), 1, guestWarnings(warnings));
    }

    @Test
    public void test_noGuestWarningForPublicPermissionsOrWithoutARoleReference() {
        defaultRoutes();
        server.json("/projects.json", list("projects", project(1, "app", true, BOTH)));

        final List<String> warnings = warnings(() -> {
            crawl(params("public_permissions", "{role}guest"));
            crawl(params("default_permissions", "{role}guest"), null, "Rguest");
        });

        assertEquals(warnings.toString(), 0, guestWarnings(warnings));
    }

    private List<String> warnings(final Runnable runnable) {
        final TestLogAppender appender = TestLogAppender.attachTo(RedmineDataStore.class);
        try {
            runnable.run();
            return appender.warnings();
        } finally {
            appender.detach();
        }
    }

    private static long guestWarnings(final List<String> warnings) {
        return warnings.stream().filter(message -> message.contains("guest role")).count();
    }

    @Test
    public void test_aRoleWithoutAKnownVisibilityFails() {
        for (final String visibility : new String[] { null, "team" }) {
            defaultRoutes();
            server.json("/roles/" + DEFAULT + ".json", role(DEFAULT, visibility, "view_issues"));

            assertTrue(fails(params()).contains("app"));
            assertEquals(0, callback.size());
        }
    }

    @Test
    public void test_anIssueWithoutIsPrivateFails() {
        defaultRoutes();
        issues(issue(1, 1, DAVE, 0, null));

        fails(params());
        assertEquals(0, server.count("/projects/app/wiki/Wiki.json"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_aJournalWithoutPrivateNotesFails() {
        defaultRoutes();
        server.json("/issues/1.json", detail(issue(1, 1, DAVE, 0, false), journal("note", null)));

        fails(params());
        assertEquals(0, callback.size());
    }

    // ===== failures =====

    @Test
    public void test_aFailedProjectFailsTheCrawlAfterTheOthers() {
        defaultRoutes();
        server.json("/projects.json", list("projects", project(2, "broken", false, BOTH), project(1, "app", false, BOTH)));
        server.on("/projects/2/memberships.json", status(403, Map.of()));

        final String message = fails(params());

        assertTrue(message, message.contains("broken"));
        assertFalse(message, message.contains(KEY));
        assertEquals(2, callback.size());
        assertEquals(List.of(server.url() + "/projects/broken"), failures);
    }

    @Test
    public void test_aNamedProjectWhichIsNotListedFails() {
        defaultRoutes();

        assertTrue(fails(params("projects", "app,archived")).contains("archived"));
        assertEquals(2, callback.size());
    }

    @Test
    public void test_onlyNamedProjectsAreRead() {
        defaultRoutes();
        server.json("/projects.json", list("projects", project(2, "other", false, BOTH), project(1, "app", false, BOTH)));

        crawl(params("projects", "app"));

        assertEquals(2, callback.size());
        assertEquals(0, server.count("/projects/2/memberships.json"));
    }

    @Test
    public void test_noProjectAtAllFails() {
        defaultRoutes();
        server.json("/projects.json", list("projects"));

        fails(params());
    }

    @Test
    public void test_aScriptFailureFailsTheCrawl() {
        defaultRoutes();
        try {
            dataStore.storeData(new DataConfig(), callback, params(), Map.of("url", "boom"), new HashMap<>());
        } catch (final DataStoreException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("could not be indexed"));
            return;
        }
        fail("the crawl must fail");
    }

    @Test
    public void test_anIndexingFailureFailsTheCrawl() {
        defaultRoutes();
        callback.failWith(new IllegalStateException("bulk rejected"));

        assertTrue(fails(params()).contains("could not be indexed"));
    }

    @Test
    public void test_serverErrorsAreRetried() {
        defaultRoutes();
        server.on("/issues/1.json", status(500, Map.of()), status(429, Map.of("Retry-After", "7")),
                ok(detail(issue(1, 1, DAVE, 0, false))));

        crawl(params());

        assertEquals(2, callback.size());
        assertEquals(List.of(1000L, 7000L), sleeps);
    }

    @Test
    public void test_retriesAreBounded() {
        defaultRoutes();
        server.on("/issues/1.json", status(502, Map.of()));

        fails(params("max_retry_count", "2"));
        assertEquals(3, server.count("/issues/1.json"));
    }

    @Test
    public void test_redirectsAreNotFollowed() {
        defaultRoutes();
        server.on("/projects.json", status(302, Map.of("Location", server.url() + "/elsewhere")));

        assertTrue(fails(params()).contains("302"));
        assertEquals(0, server.count("/elsewhere"));
    }

    @Test
    public void test_settingsAreChecked() {
        assertTrue(fails(params("url", "ftp://example.com")).contains("url"));
        assertTrue(fails(params("url", "")).contains("url"));
        assertTrue(fails(params("api_key", "")).contains("api_key"));
        assertTrue(fails(params("content", "issues,attachments")).contains("content"));
        assertTrue(fails(params("projects", "../x")).contains("projects"));
        assertEquals(0, server.requests().size());
    }

    @Test
    public void test_keepExpiresDocsIsOffWhileTheRolesAreUsed() {
        assertEquals("false", keepExpiresDocs("user_name=login", "role=redmine.roles"));
        assertNull("no reference", keepExpiresDocs("user_name=login", "url=redmine.url"));
        assertNull("no script", keepExpiresDocs("user_name=login", ""));
        assertEquals("true", keepExpiresDocs("keep_expires_docs=true", "role=redmine.roles"));
    }

    private String keepExpiresDocs(final String handlerParameter, final String handlerScript) {
        final DataConfig dataConfig = new DataConfig();
        dataConfig.setHandlerParameter(handlerParameter);
        dataConfig.setHandlerScript(handlerScript);
        dataConfig.setBoost(1.0f);
        final RedmineDataStore store = new RedmineDataStore() {
            @Override
            protected void storeData(final DataConfig config, final org.codelibs.fess.ds.callback.IndexUpdateCallback callback,
                    final DataStoreParams paramMap, final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
                // only the parameters are of interest
            }
        };
        final DataStoreParams initParamMap = new DataStoreParams();
        store.store(dataConfig, callback, initParamMap);
        return initParamMap.getAsString("keep_expires_docs");
    }
}
