"""WSGI entry point for a personal group application broker."""

import os
from group_join import configured_broker


def create_application(env=None):
    return configured_broker(os.environ if env is None else env)
