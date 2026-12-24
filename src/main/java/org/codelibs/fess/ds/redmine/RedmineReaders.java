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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Who may read the issues and the wiki of a project, derived from its memberships and the roles of its
 * members the way Redmine derives it. Administrators and non-members are not added.
 */
public class RedmineReaders {

    private static final Logger logger = LogManager.getLogger(RedmineReaders.class);

    /** What a Redmine user is called in Fess. */
    public enum UserName {
        /** The login of the user. */
        LOGIN,
        /** The mail address of the user. */
        MAIL
    }

    /** Which issues a role shows. */
    private enum Visibility {
        ALL, DEFAULT, OWN
    }

    private record Role(boolean wiki, boolean issues, Visibility visibility) {
    }

    private final RedmineClient client;

    /** The Fess role of each active user. */
    private final Map<Long, String> users = new HashMap<>();

    /** The users of each group. */
    private final Map<Long, Set<Long>> groups = new HashMap<>();

    private final Map<Long, Role> roles = new HashMap<>();

    /**
     * Reads the active users and the groups.
     *
     * @param client the client
     * @param userName what a user is called in Fess
     */
    public RedmineReaders(final RedmineClient client, final UserName userName) {
        this.client = client;
        final SystemHelper systemHelper = ComponentUtil.getSystemHelper();
        final List<String> guestRoles = ComponentUtil.getFessConfig().getSearchGuestRoleList();
        // locked and registered users are not listed
        client.forEach("/users.json?status=1", "users", user -> {
            final String name = user.path(userName.name().toLowerCase(Locale.ROOT)).asText("").trim().toLowerCase(Locale.ROOT);
            // Fess drops everything up to a backslash from such a name, which would name someone else
            final String role = name.isEmpty() || name.contains("\\") ? null : systemHelper.getSearchRoleByUser(name);
            if (role == null || guestRoles.contains(role)) {
                logger.warn("The Redmine user {} has no name which can be a user role and is left out.", user.path("id").asLong());
            } else {
                users.put(user.path("id").asLong(), role);
            }
        });
        for (final JsonNode group : array(client.get("/groups.json"), "groups")) {
            final long id = group.path("id").asLong();
            final Set<Long> members = new LinkedHashSet<>();
            array(client.get("/groups/" + id + ".json?include=users").path("group"), "users")
                    .forEach(user -> members.add(user.path("id").asLong()));
            groups.put(id, members);
        }
    }

    /**
     * Reads the memberships of a project.
     *
     * @param projectId the project
     * @return its readers
     */
    public ProjectReaders of(final long projectId) {
        final Map<Long, List<Role>> members = new HashMap<>();
        final boolean[] builtin = new boolean[1];
        client.forEach("/projects/" + projectId + "/memberships.json", "memberships", membership -> {
            final Set<Long> ids = new LinkedHashSet<>();
            if (membership.has("user")) {
                ids.add(membership.path("user").path("id").asLong());
            } else if (membership.has("group")) {
                final Set<Long> group = groups.get(membership.path("group").path("id").asLong());
                if (group == null) {
                    throw new DataStoreException("Redmine does not list a group which is a member of the project " + projectId + ".");
                }
                ids.addAll(group);
            } else {
                // the groups of all non-members or of anonymous users
                builtin[0] = true;
                return;
            }
            final List<Role> granted = new ArrayList<>();
            array(membership, "roles").forEach(role -> granted.add(getRole(role.path("id").asLong())));
            ids.forEach(id -> members.computeIfAbsent(id, key -> new ArrayList<>()).addAll(granted));
        });
        return new ProjectReaders(members, builtin[0]);
    }

    private Role getRole(final long id) {
        final Role cached = roles.get(id);
        if (cached != null) {
            return cached;
        }
        final JsonNode role = client.get("/roles/" + id + ".json").path("role");
        final Set<String> permissions = new LinkedHashSet<>();
        array(role, "permissions").forEach(permission -> permissions.add(permission.asText()));
        final Visibility visibility = switch (role.path("issues_visibility").asText("")) {
        case "all" -> Visibility.ALL;
        case "default" -> Visibility.DEFAULT;
        case "own" -> Visibility.OWN;
        default -> throw new DataStoreException("Redmine does not say which issues the role " + id + " shows (issues_visibility).");
        };
        final Role value = new Role(permissions.contains("view_wiki_pages"), permissions.contains("view_issues"), visibility);
        roles.put(id, value);
        return value;
    }

    private static JsonNode array(final JsonNode node, final String field) {
        final JsonNode value = node.path(field);
        if (!value.isArray()) {
            throw new DataStoreException("Redmine did not return " + field + ".");
        }
        return value;
    }

    /** The readers of one project. */
    public class ProjectReaders {

        private final Map<Long, List<Role>> members;

        private final boolean builtinGroup;

        private ProjectReaders(final Map<Long, List<Role>> members, final boolean builtinGroup) {
            this.members = members;
            this.builtinGroup = builtinGroup;
        }

        /**
         * Returns whether the group of all non-members or of anonymous users is a member.
         *
         * @return {@code true} when the project sets its own roles for them
         */
        public boolean hasBuiltinGroup() {
            return builtinGroup;
        }

        /**
         * Returns who may read the wiki.
         *
         * @return their Fess roles
         */
        public List<String> getWikiRoles() {
            return users.entrySet()
                    .stream()
                    .filter(user -> members.getOrDefault(user.getKey(), List.of()).stream().anyMatch(Role::wiki))
                    .map(Map.Entry::getValue)
                    .distinct()
                    .toList();
        }

        /**
         * Returns who may read an issue.
         *
         * @param isPrivate whether the issue is private
         * @param authorId the author
         * @param assigneeId the assigned user or group, or 0
         * @return their Fess roles
         */
        public List<String> getIssueRoles(final boolean isPrivate, final long authorId, final long assigneeId) {
            return users.entrySet().stream().filter(user -> {
                final long id = user.getKey();
                final boolean involved = id == authorId || id == assigneeId || groups.getOrDefault(assigneeId, Set.of()).contains(id);
                return members.getOrDefault(id, List.of())
                        .stream()
                        .anyMatch(role -> role.issues() && (role.visibility() == Visibility.ALL
                                || role.visibility() == Visibility.DEFAULT && !isPrivate || involved));
            }).map(Map.Entry::getValue).distinct().toList();
        }
    }
}
