# Emisoras de Radio Mundo

Lista de emisoras de radio por internet para la aplicación Radio Mundo. Los datos son de
[Radio Browser](https://www.radio-browser.info), un catálogo comunitario de dominio público.

- **Lista:** `emisoras.json.gz`, en la versión [`lista`](../../releases/tag/lista).
- **Renovación:** el día 1 de cada mes, con la acción «Publicar lista de emisoras». También se puede
  lanzar a mano desde la pestaña *Actions*.
- **Contenido:** los mismos campos que en Radio Browser: `stationuuid`, `name`, `url_resolved`,
  `countrycode`, `tags`, `bitrate`, `clickcount` y `favicon` (la dirección del logo).
- **Logos:** a las emisoras populares que no tienen se les busca el icono de su propia web. Los
  logos son de cada emisora; aquí solo se guarda su dirección.

Para generarla en un ordenador con Java 17 o superior: `java Generar.java`
