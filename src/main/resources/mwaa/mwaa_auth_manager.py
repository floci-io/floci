"""The auth manager of an Amazon MWAA environment whose users sign in with IAM Identity Center."""

from __future__ import annotations

import json
import logging
import os
from typing import TYPE_CHECKING, Any
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from airflow.api_fastapi.auth.managers.base_auth_manager import BaseAuthManager
from airflow.api_fastapi.auth.managers.models.base_user import BaseUser
from airflow.configuration import conf
from airflow.models.connection import Connection
from airflow.models.dag import DagModel
from airflow.models.dagbundle import DagBundleModel
from airflow.models.pool import Pool
from airflow.models.variable import Variable
from airflow.providers.fab.auth_manager.fab_auth_manager import FabAuthManager
from airflow.utils.session import create_session
from sqlalchemy import select

if TYPE_CHECKING:
    from collections.abc import Callable

log = logging.getLogger(__name__)

# Where Floci answers whether the role of a session allows a request.
CHECK_URL = "FLOCI_MWAA_CHECK_AUTHORIZATION_URL"
CHECK_SECONDS = 10


class MwaaUser(BaseUser):
    """
    A user of the Flask-AppBuilder auth manager, with the teams of the sign-in, which its token carries.

    With IAM enforcement on, the token also names the session of the Permission Set's role to check each request of.
    """

    def __init__(self, user: Any, teams: list[str], session: str | None = None) -> None:
        self._user = user
        self.teams = frozenset(teams)
        self.session = session

    def __getattr__(self, name: str) -> Any:
        return getattr(self._user, name)

    def get_id(self) -> str:
        return str(self._user.get_id())

    def get_name(self) -> str:
        return self._user.get_name()


class MwaaAuthManager(FabAuthManager):
    """
    Keeps what belongs to a team to its members, and asks for each request whether the user's role allows it.

    What belongs to no team is shared by all users. Each of Airflow's checks names the team a resource belongs to.
    The role is checked as Amazon MWAA's CheckAuthorization does, with the resource and the action of the request.
    """

    # The Flask-AppBuilder ones return everything, whichever team it belongs to.
    get_authorized_connections = BaseAuthManager.get_authorized_connections
    get_authorized_dag_ids = BaseAuthManager.get_authorized_dag_ids
    get_authorized_pools = BaseAuthManager.get_authorized_pools
    get_authorized_variables = BaseAuthManager.get_authorized_variables

    def create_token(self, headers: dict[str, str], body: dict[str, Any]) -> MwaaUser | None:
        user = super().create_token(headers, body)
        return None if user is None else MwaaUser(user, body.get("teams", []), body.get("session"))

    def serialize_user(self, user: MwaaUser) -> dict[str, Any]:
        claims = {**super().serialize_user(user), "teams": sorted(user.teams)}
        return {**claims, "session": user.session} if user.session else claims

    def deserialize_user(self, token: dict[str, Any]) -> MwaaUser:
        return MwaaUser(super().deserialize_user(token), token.get("teams", []), token.get("session"))

    def get_extra_menu_items(self, *, user) -> list[Any]:
        # The Security menu, which the user guide says is not available with IAM Identity Center.
        return []

    def _get_teams(self) -> set[str]:
        # The environment's teams are the ones of its DAG bundles.
        return set()

    def is_authorized_team(self, *, method, user, details=None) -> bool:
        return details is not None and self._shares_team(user, details.name)

    def is_authorized_connection(self, *, method, user, details=None) -> bool:
        team_name = details and self._team_name(details.team_name, details.conn_id, Connection.get_team_name)
        return (
            self._shares_team(user, team_name)
            and super().is_authorized_connection(method=method, user=user, details=details)
            and self._role_allows(user, "connection", method, details and details.conn_id)
        )

    def is_authorized_pool(self, *, method, user, details=None) -> bool:
        team_name = details and self._team_name(details.team_name, details.name, Pool.get_team_name)
        return (
            self._shares_team(user, team_name)
            and super().is_authorized_pool(method=method, user=user, details=details)
            and self._role_allows(user, "pool", method, details and details.name)
        )

    def is_authorized_variable(self, *, method, user, details=None) -> bool:
        team_name = details and self._team_name(details.team_name, details.key, Variable.get_team_name)
        return (
            self._shares_team(user, team_name)
            and super().is_authorized_variable(method=method, user=user, details=details)
            and self._role_allows(user, "variable", method, details and details.key)
        )

    def is_authorized_asset(self, *, method, user, details=None) -> bool:
        return super().is_authorized_asset(method=method, user=user, details=details) and self._role_allows(
            user, "asset", method, details and details.id
        )

    def is_authorized_asset_alias(self, *, method, user, details=None) -> bool:
        return super().is_authorized_asset_alias(method=method, user=user, details=details) and self._role_allows(
            user, "asset_alias", method, details and details.id
        )

    def is_authorized_configuration(self, *, method, user, details=None) -> bool:
        return super().is_authorized_configuration(method=method, user=user, details=details) and self._role_allows(
            user, "configuration", method, details and details.section
        )

    def is_authorized_view(self, *, access_view, user, **others) -> bool:
        return super().is_authorized_view(access_view=access_view, user=user, **others) and self._role_allows(
            user, "view", "GET", access_view.value
        )

    def is_authorized_custom_view(self, *, method, resource_name, user) -> bool:
        return super().is_authorized_custom_view(
            method=method, resource_name=resource_name, user=user
        ) and self._role_allows(user, "custom_view", method, resource_name)

    def is_authorized_dag(self, *, method, user, access_entity=None, details=None) -> bool:
        if details and not self._shares_team(user, details.team_name):
            return False
        if details and details.id and self._of_removed_teams({details.id}):
            return False
        return super().is_authorized_dag(
            method=method, user=user, access_entity=access_entity, details=details
        ) and self._role_allows(user, "dag", method, details and details.id, access_entity and access_entity.value)

    def filter_authorized_dag_ids(self, *, dag_ids, user, method="GET", team_name=None) -> set[str]:
        if not self._shares_team(user, team_name):
            return set()
        if not super().is_authorized_dag(method=method, user=user):
            return set()
        kept = dag_ids - self._of_removed_teams(dag_ids)
        if method == "GET":
            # The user guide: the DAG list asks for LIST, without a DAG.
            return kept if self._role_allows(user, "dag", "LIST") else set()
        return {dag_id for dag_id in kept if self._role_allows(user, "dag", method, dag_id)}

    @staticmethod
    def _role_allows(user, resource_type, action, resource_id=None, access_entity=None) -> bool:
        """Whether the policies of the role the user signed in with allow the request. No answer allows nothing."""
        if not user.session:
            return True
        check = {
            "Session": user.session,
            "ResourceType": resource_type,
            "ResourceAction": action,
            "ResourceId": resource_id,
            "DagAccessEntity": access_entity,
        }
        body = json.dumps({member: str(value) for member, value in check.items() if value is not None}).encode()
        request = Request(os.environ[CHECK_URL], body, {"Content-Type": "application/json"})
        try:
            with urlopen(request, timeout=CHECK_SECONDS):
                return True
        except HTTPError as refusal:
            if refusal.code != 403:
                log.warning("Could not check a request with IAM: HTTP %s", refusal.code)
        except OSError as failure:
            log.warning("Could not check a request with IAM: %s", failure)
        return False

    @staticmethod
    def _team_name(named: str | None, resource: str | None, stored: Callable[[str], str | None]) -> str | None:
        """Return the team of a resource, which Airflow does not name once the environment has no teams left."""
        if named or not resource or conf.getboolean("core", "multi_team"):
            return named
        return stored(resource)

    @staticmethod
    def _shares_team(user: MwaaUser, team_name: str | None) -> bool:
        return not team_name or team_name in user.teams

    @staticmethod
    def _of_removed_teams(dag_ids: set[str]) -> set[str]:
        """Return the DAGs whose folder the environment no longer has, which Airflow keeps without their team."""
        with create_session() as session:
            return set(
                session.scalars(
                    select(DagModel.dag_id)
                    .join(DagBundleModel, DagModel.bundle_name == DagBundleModel.name)
                    .where(DagModel.dag_id.in_(dag_ids), DagBundleModel.active.is_(False))
                )
            )
