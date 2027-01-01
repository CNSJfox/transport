# -*- coding: utf-8 -*-
"""为半成品的 es_es/fr_fr/pt_br/ru_ru 语言文件补充线路图界面与通用 UI 键。"""
import json
import os
import tempfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
LANG_DIR = os.path.join(ROOT, "src", "main", "resources", "assets", "transport", "lang")

TRANSLATIONS = {
    "es_es": {
        "transport.ui.done": "Hecho",
        "transport.railmap.title": "Mapa de líneas de tren",
        "transport.railmap.no_line": "No hay líneas de tren cerca",
        "transport.railmap.current": "Línea actual: %s",
        "transport.railmap.nearby_none": "Ninguna línea de tren a menos de 16 bloques",
        "transport.railmap.hint": "Rueda para acercar · Arrastra para mover · Haz clic en una estación accesible",
        "transport.railmap.click_to_go": "Haz clic para ir",
        "transport.railmap.unreachable": "No se puede ir ahora",
        "transport.railmap.reset": "Restablecer vista",
        "transport.railmap.make_map": "Obtener mapa",
    },
    "fr_fr": {
        "transport.ui.done": "Terminé",
        "transport.railmap.title": "Plan des lignes de train",
        "transport.railmap.no_line": "Aucune ligne de train à proximité",
        "transport.railmap.current": "Ligne actuelle : %s",
        "transport.railmap.nearby_none": "Aucune ligne de train à moins de 16 blocs",
        "transport.railmap.hint": "Molette pour zoomer · Glisser pour déplacer · Cliquer sur une gare accessible",
        "transport.railmap.click_to_go": "Cliquer pour y aller",
        "transport.railmap.unreachable": "Impossible d'y aller pour l'instant",
        "transport.railmap.reset": "Réinitialiser la vue",
        "transport.railmap.make_map": "Obtenir la carte",
    },
    "pt_br": {
        "transport.ui.done": "Concluído",
        "transport.railmap.title": "Mapa das linhas de trem",
        "transport.railmap.no_line": "Nenhuma linha de trem por perto",
        "transport.railmap.current": "Linha atual: %s",
        "transport.railmap.nearby_none": "Nenhuma linha de trem em até 16 blocos",
        "transport.railmap.hint": "Roda para zoom · Arraste para mover · Clique numa estação acessível",
        "transport.railmap.click_to_go": "Clique para ir",
        "transport.railmap.unreachable": "Não é possível ir agora",
        "transport.railmap.reset": "Redefinir visão",
        "transport.railmap.make_map": "Obter mapa",
    },
    "ru_ru": {
        "transport.ui.done": "Готово",
        "transport.railmap.title": "Схема железных дорог",
        "transport.railmap.no_line": "Рядом нет железных дорог",
        "transport.railmap.current": "Текущая линия: %s",
        "transport.railmap.nearby_none": "В пределах 16 блоков нет линий",
        "transport.railmap.hint": "Колесо — масштаб · Перетаскивание — сдвиг · Клик по доступной станции",
        "transport.railmap.click_to_go": "Нажмите, чтобы поехать",
        "transport.railmap.unreachable": "Пока недоступно",
        "transport.railmap.reset": "Сбросить вид",
        "transport.railmap.make_map": "Получить карту",
    },
}


def main():
    for locale, entries in TRANSLATIONS.items():
        path = os.path.join(LANG_DIR, locale + ".json")
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        added = 0
        for key, value in entries.items():
            if key not in data:
                data[key] = value
                added += 1
        text = json.dumps(data, ensure_ascii=False, indent="\t") + "\n"
        # 先写临时文件再原子替换
        fd, tmp = tempfile.mkstemp(dir=os.path.dirname(path), suffix=".json")
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        os.replace(tmp, path)
        print(locale, "keys", len(data), "added", added)


if __name__ == "__main__":
    main()
