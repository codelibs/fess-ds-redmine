Redmine Data Store for Fess
[![Java CI with Maven](https://github.com/codelibs/fess-ds-redmine/actions/workflows/maven.yml/badge.svg)](https://github.com/codelibs/fess-ds-redmine/actions/workflows/maven.yml)
==========================

> **Experimental.** This plugin is new, and its parameters and behaviour may change. Try it, and if
> something does not work as you expect, please report it in
> [Issues](https://github.com/codelibs/fess-ds-redmine/issues).

## Overview

Redmine Data Store is an extension for Fess Data Store Crawling. It indexes the issues and wiki
pages of Redmine projects, and can limit each document to the project members who may see it.

It needs Fess 15.11 or later: an older Fess removes the documents of earlier crawls when a crawl
fails. It is tested with Redmine 6.1.

## Installation

There is no released version yet. Build the jar with `mvn package`, place it in
`$FESS_HOME/app/WEB-INF/plugin` (`/usr/share/fess/app/WEB-INF/plugin` for a package install) and
restart Fess.

## Crawling Setting

Turn on the REST API in Redmine (Administration > Settings > API), and take the API key of an
administrator from that account's page. **Such a key has the full rights of the administrator,
including writing**; the plugin only reads.

Create the configuration under Crawler > Data Store, with `RedmineDataStore` as the handler name.

Parameter:

```
url=https://redmine.example.com
api_key=<API key of an administrator>
user_name=login
```

Script:

```
url=redmine.url
title=redmine.title
content=redmine.content
digest=redmine.content
last_modified=redmine.updated
role=redmine.roles
```

### Script fields

| Field | Description |
| --- | --- |
| `redmine.type` | `issue` or `wiki`. |
| `redmine.project` | The project identifier. |
| `redmine.url` | The page on Redmine. |
| `redmine.title` | The subject of an issue, or the title of a wiki page. |
| `redmine.content` | The description followed by the notes, or the wiki text. |
| `redmine.author` | The name of the author. |
| `redmine.created`, `redmine.updated` | Dates. |
| `redmine.number`, `redmine.tracker`, `redmine.state` | Issues. |
| `redmine.roles` | The roles of those who may see the document; see [Permissions](#permissions). |

## Parameters

| Parameter | Description | Default |
| --- | --- | --- |
| `url` | The URL of Redmine, with its sub path if it has one. It is also the base of the document URLs. | |
| `api_key` | The API key of an administrator. | |
| `projects` | Comma-separated project identifiers. Empty means every project which is not archived. Subprojects are not implied: list them too. | |
| `content` | Any of `issues`, `wiki`. | `issues,wiki` |
| `user_name` | What a Fess user is called: `login` or `mail`. Required when a script uses `redmine.roles`. | |
| `default_permissions` | Permissions such as `{role}admin`, added to `redmine.roles`. | |
| `public_permissions` | Permissions added to `redmine.roles` of public projects, such as `{role}guest`. | |
| `max_retry_count` | Retries of a failed request. | `3` |
| `connection_timeout`, `read_timeout` | Milliseconds. | `10000`, `30000` |

`api_key` is not visible to scripts, and Fess encrypts it.

## What is indexed

- One document for each issue: subject, description and notes. **Private notes are not indexed.**
- One document for each wiki page, with its current text as written: macros such as `{{include}}`
  are not expanded.
- Only in projects with the issue tracking or wiki module enabled. Closed projects are indexed,
  archived ones are not.

## Permissions

The plugin offers who may see a document as `redmine.roles`, and the script decides whether to use it:

```
role=redmine.roles
```

`redmine.roles` holds:

- the users who are members of the project of the document and whose role there allows seeing it;
- `default_permissions`;
- the **Permissions** field of the data config;
- `public_permissions`, for a public project (see below).

There are no group roles.

**Remove `{role}guest` from the Permissions field.** A new data config has it by default, and it is
added to `redmine.roles` like the rest of the field, so private content, private issues included, is
searchable by everyone until it is removed. A crawl logs a warning when the field or
`default_permissions` holds a guest role.

Without a script value which refers to `redmine.roles`, a document has just the **Permissions** field:
no member is looked up, `user_name` is not needed, and `default_permissions` and `public_permissions`
have no effect. Private issues are then found by whoever that field names.

| Document | Who gets a role |
| --- | --- |
| Wiki page | Members with a role which has "View wiki". |
| Issue | Members with a role which has "View issues" and shows all issues; or shows all non-private issues, and the issue is not private; or the member is the author or assignee, or a group of the member is the assignee. |

Locked users get no role. `user_name` says which name of a Redmine user matches the name Fess knows:

| `user_name` | Name | Notes |
| --- | --- | --- |
| `mail` | The email address of the account | Use it where Fess users are named by their address. |
| `login` | The Redmine login | Only where the accounts of Redmine and Fess come from the same directory. A Redmine with self-registration lets people choose their login, which can then equal the name of another person in Fess. |

The role is made from the name as Redmine gives it, so it has to match the name Fess knows, case
included. Use `public_permissions`, not `default_permissions`, for what only public projects should
grant.

### Public projects

Without `public_permissions`, `redmine.roles` names no one else for a public project than for a
private one. Setting it is your statement that **everyone it names may view the issues and wiki of public
projects**: the plugin does not check what the "Non member" and "Anonymous" roles of your Redmine
allow. It is not added to private issues, nor to a project which lists "Non member users" or
"Anonymous users" among its members.

`{role}guest` reaches anonymous searches only: a signed-in Fess user does not have the guest role. To
show public projects to signed-in users as well, add a permission they all have, such as
`{role}guest,{group}staff`.

## Failures and revocation

Every crawl reads everything. When a project, a listing, a permission lookup, an issue or a wiki page
cannot be read, or a document cannot be indexed, the crawl fails, so Fess keeps the documents of the
previous crawls. The crawler job still ends as `ok`; see the failure URLs and the crawler log.

When a script uses `redmine.roles`, `keep_expires_docs=false` is set unless the data config sets it, so a
crawl which succeeds removes the documents which were not read, including those with the roles of a
user whose access was revoked. **While crawls fail, those documents stay searchable until they
expire** (the cleanup period, 3 days by default), so watch the failure URLs.

## Limitations

- **Tracker restrictions of roles are not applied.** A role which shows the issues of some trackers
  only is treated as showing those of every tracker, because the REST API does not report the
  restriction. Do not index projects where this matters.
- A member of a public project whose role there shows less than "Non member" does is still reached by
  `public_permissions`, if it names a permission that member has.
- Found by fewer people than in Redmine: administrators who are not members, non-members who see
  an issue as its author or assignee, and people who see a project through its "Non member users" or
  "Anonymous users" member. Use `default_permissions` for administrators.
- Custom fields, attachments, forums, news, documents, files and the history of wiki pages are not
  indexed.
- No incremental crawl. Each issue and wiki page takes one request.
- An issue deleted while the listing is being read can make another one be skipped until the next
  crawl, and one deleted before it is read makes that crawl fail.
