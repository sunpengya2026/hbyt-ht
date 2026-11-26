"""技能包。

每个模块一个技能，命名规则：`<name>_skill.py` → 路由 `/skills/<name>`。
新增技能只需在此登记，`main.py` 会自动挂载。
"""

from . import annotation_skill, curve_skill, text_skill

REGISTRY = {
    "annotation": annotation_skill,
    "curve": curve_skill,
    "text": text_skill,
}
