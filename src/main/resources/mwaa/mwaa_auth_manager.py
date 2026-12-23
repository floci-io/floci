"""The auth manager of an Amazon MWAA environment whose users sign in with IAM Identity Center."""

from __future__ import annotations

from typing import TYPE_CHECKING, Any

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


class MwaaUser(BaseUser):
    """A user of the Flask-AppBuilder auth manager, with the teams of the sign-in, which its token carries."""

    def __init__(self, user: Any, teams: list[str]) -> None:
        self._user = user
        self.teams = frozenset(teams)

    def __getattr__(self, name: str) -> Any:
        return getattr(self._user, name)

    def get_id(self) -> str:
        return str(self._user.get_id())

    def get_name(self) -> str:
        return self._user.get_name()


class MwaaAuthManager(FabAuthManager):
    """
    Keeps what belongs to a team to its members, which the Flask-AppBuilder auth manager does not.

    What belongs to no team is shared by all users. Each of Airflow's checks names the team a resource belongs to.
    """

    # The Flask-AppBuilder ones return everything, whichever team it belongs to.
    get_authorized_connections = BaseAuthManager.get_authorized_connections
    get_authorized_dag_ids = BaseAuthManager.get_authorized_dag_ids
    get_authorized_pools = BaseAuthManager.get_authorized_pools
    get_authorized_variables = BaseAuthManager.get_authorized_variables

    def create_token(self, headers: dict[str, str], body: dict[str, Any]) -> MwaaUser | None:
        user = super().create_token(headers, body)
        return None if user is None else MwaaUser(user, body.get("teams", []))

    def serialize_user(self, user: MwaaUser) -> dict[str, Any]:
        return {**super().serialize_user(user), "teams": sorted(user.teams)}

    def deserialize_user(self, token: dict[str, Any]) -> MwaaUser:
        return MwaaUser(super().deserialize_user(token), token.get("teams", []))

    def _get_teams(self) -> set[str]:
        # The environment's teams are the ones of its DAG bundles.
        return set()

    def is_authorized_team(self, *, method, user, details=None) -> bool:
        return details is not None and self._shares_team(user, details.name)

    def is_authorized_connection(self, *, method, user, details=None) -> bool:
        team_name = details and self._team_name(details.team_name, details.conn_id, Connection.get_team_name)
        return self._shares_team(user, team_name) and super().is_authorized_connection(
            method=method, user=user, details=details
        )

    def is_authorized_pool(self, *, method, user, details=None) -> bool:
        team_name = details and self._team_name(details.team_name, details.name, Pool.get_team_name)
        return self._shares_team(user, team_name) and super().is_authorized_pool(
            method=method, user=user, details=details
        )

    def is_authorized_variable(self, *, method, user, details=None) -> bool:
        team_name = details and self._team_name(details.team_name, details.key, Variable.get_team_name)
        return self._shares_team(user, team_name) and super().is_authorized_variable(
            method=method, user=user, details=details
        )

    def is_authorized_dag(self, *, method, user, access_entity=None, details=None) -> bool:
        if details and not self._shares_team(user, details.team_name):
            return False
        if details and details.id and self._of_removed_teams({details.id}):
            return False
        return super().is_authorized_dag(method=method, user=user, access_entity=access_entity, details=details)

    def filter_authorized_dag_ids(self, *, dag_ids, user, method="GET", team_name=None) -> set[str]:
        if not self._shares_team(user, team_name):
            return set()
        authorized = super().is_authorized_dag(method=method, user=user)
        return dag_ids - self._of_removed_teams(dag_ids) if authorized else set()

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
