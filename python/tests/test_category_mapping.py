"""两张类别映射表必须覆盖 ``ErrorCategory`` 的每一个取值。

没有这条的话，新增一个类别是【静默】漏掉的：映射表少一项，直到某天真有一条
那个类别的错误流过来，才在生产上炸成 KeyError —— 而那时它已经把一个本该是
409 的响应变成了 500。

这一条就是加 CONFLICT 时踩出来的：两张表都得改，而两张表都不会因为漏改而变红。
"""

import pytest

from sqp.server import _CATEGORY_PB, _GRPC_STATUS
from sqp.validator.errors import ErrorCategory


@pytest.mark.parametrize("category", list(ErrorCategory))
def test_every_category_maps_to_a_grpc_status(category):
    assert category in _GRPC_STATUS, (
        f"{category.name} 没有 gRPC status 映射 —— 真出这类错误时会 KeyError"
    )


@pytest.mark.parametrize("category", list(ErrorCategory))
def test_every_category_maps_to_a_proto_enum(category):
    assert category in _CATEGORY_PB, (
        f"{category.name} 没有 proto 枚举映射 —— 错误信封里的 category 会丢"
    )
