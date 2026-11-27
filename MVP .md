  
IDEA DE PROYECTO

### **Motor de "Reading Wrapped" y Análisis de Hábitos (Data-Intensive & Event-Driven)**

Una plataforma donde los usuarios importan su historial de lectura (archivos CSV de Goodreads/StoryGraph o exports de Kindle) y el sistema procesa estadísticas complejas, rachas, recomendaciones basadas en patrones y genera tarjetas visuales compartibles a fin de año.

* **Por qué sirve para arquitectura:** Un CSV con 500 libros no se procesa en un request HTTP síncrono. Te obliga a subir el archivo a **AWS S3**, disparar un evento (mediante **SQS** o **EventBridge**) que levante un worker en **Docker** (ECS/Fargate) para parsear, enriquecer los datos (llamando a APIs externas como OpenLibrary con *rate-limiting* y *retries*) y guardar métricas agregadas.  
* **Desafío técnico:** Procesamiento asíncrono, manejo de fallos parciales en lotes (*Dead Letter Queues*), idempotencia (que subir el mismo CSV dos veces no duplique lecturas) y estrategias de caché con Redis para los dashboards.

### **La Fuente de Datos Externa: Open Library API (Gratuita y Abierta)**

Para no tener que registrar millones de libros, consumiremos la API de [**Open Library**](https://openlibrary.org/developers/api) (un proyecto sin fines de lucro de Internet Archive).

* **Qué nos da:** Títulos, autores, portadas, años de publicación, géneros (subjects) y descripciones, usando identificadores estándar como el ISBN o el ID de Open Library.  
* **El desafío de arquitectura (Rate Limiting):** Como es un servicio gratuito, no podemos saturarlo a peticiones cada vez que un usuario pide recomendaciones. Aquí es donde entra **Docker (Redis)** para cachear las consultas y no "pegarle" a la API externa constantemente.

### **2\. El "Frío" del Historial: Los datos que sube el usuario**

Cuando el usuario suba su `.csv` de Goodreads, tu worker (en Docker/ECS) va a procesar los datos.

* Si en el CSV dice que el usuario leyó *"El Psicoanalista" de John Katzenbach*, tu sistema guardará en tu base de datos (PostgreSQL/RDS) la relación: `Usuario X leyó el Libro con ISBN Y en la fecha Z, con 4 estrellas`.  
* Si es un libro que nunca nadie había registrado en tu app, tu backend asíncrono irá a buscar el detalle a Open Library, lo traerá y lo guardará en tu "base de datos local de catálogo" para enriquecerlo.

### **¿Cómo se vería esto en tu arquitectura de AWS y Docker?**

* **El "Ingestion Worker" (Docker en ECS Fargate):** Lee el CSV, extrae los títulos/ISBNs y los mete a una cola (**AWS SQS**).  
* **El "Enricher Worker" (Docker en ECS Fargate):** Consume la cola, llama a la API de **Open Library** para traer portadas y géneros, y guarda todo estructurado en **PostgreSQL**.  
* **El "Recommendation Engine" (Docker/Python o Node.js):** Corre de fondo (o se activa bajo demanda mediante un evento asíncrono) analizando los patrones guardados en tu base de datos para generar una lista de "Recomendados para vos" y guardarla en la base de datos de consulta rápida.

Para construir el motor de **"Reading Wrapped"** sin que el servidor colapse ni se dupliquen lecturas cuando miles de usuarios suban sus CSVs a fin de año, tienes que combinar **desacoplamiento total**, **almacenamiento híbrido** y **tolerancia a fallos de terceros**.

### **1\. Patrones de Arquitectura y Flujo de Datos**

En lugar de recibir el CSV en el backend de Java y procesarlo en el mismo hilo HTTP, aplicamos cuatro patrones clave:

* **Claim Check Pattern \+ Presigned URLs (Subida directa a S3):** Tu API en Spring Boot **nunca recibe el archivo CSV**. El cliente pide permiso a tu API, esta genera una **URL prefirmada (Presigned URL)** de AWS S3 con validez de 5 minutos, y el navegador sube el CSV directamente a S3. Esto libera la memoria RAM y el ancho de banda de tu servidor Java.  
*   
* **Arquitectura Orientada a Eventos \+ Competing Consumers (S3 \-\> EventBridge/SQS \-\> ECS Workers):** Cuando S3 detecta el archivo (ObjectCreated), envía un mensaje a una cola **Amazon SQS**. Detrás de esa cola hay un grupo de contenedores Java en **ECS Fargate** que consumen mensajes en paralelo. Si a fin de año suben 10.000 archivos juntos, la cola absorbe el pico y tus workers procesan a su ritmo sin caerse.  
    
* **Fan-Out / Procesamiento por Lotes (Chunking):** Un CSV de 500 libros no debe procesarse como una sola unidad indivisible (si falla el libro 499, no quieres repetir los 498 anteriores). El primer worker lee el CSV de S3, valida el formato y **divide el trabajo** en lotes pequeños (ej. 10 mensajes de 50 libros cada uno) o eventos individuales por libro hacia una segunda cola de enriquecimiento.  
    
* **CQRS Ligero (Separación de Escritura y Lectura):** El flujo pesado que parsea, consulta APIs externas y calcula rachas **pre-calcula el resultado** y lo deja listo en una vista materializada o documento JSON. Cuando el usuario abre su "Reading Wrapped", la API solo hace una lectura directa en milisegundos sin ejecutar un solo GROUP BY en vivo.


### **2\. Estrategia de Bases de Datos y Almacenamiento**

Cada etapa del pipeline tiene necesidades distintas de lectura, escritura e idempotencia:

| Capa / Motor | Rol en "Reading Wrapped" | Cómo resuelve la Idempotencia y el Rendimiento |
| :---- | :---- | :---- |
| **Amazon S3** | Almacenamiento de archivos crudos (.csv) e imágenes finales generadas (tarjetas PNG/WebP para redes sociales). | Guarda el archivo original con un hash SHA-256 del contenido para detectar si el usuario subió exactamente el mismo archivo dos veces. |
| **PostgreSQL (RDS)** | Base de datos transaccional principal: Usuarios, Catálogo global de libros (books), Historial de lectura (user\_reads) y Estado de importación (import\_jobs). | **Idempotencia dura:** Clave única compuesta UNIQUE (user\_id, isbn\_or\_external\_id, date\_read). Al insertar lotes desde Spring Boot, usas INSERT ... ON CONFLICT (user\_id, book\_id, date\_read) DO UPDATE (*Upsert*). Si el usuario sube el CSV 5 veces, la base no duplica nada. |
| **Columna** JSONB **(en Postgres) o DynamoDB** | Almacena el **Snapshot anual pre-calculado** (total de páginas, géneros favoritos, racha más larga, top autores). | Evita recalcular métricas complejas en cada visita. Se actualiza al finalizar el procesamiento del lote. |
| **Redis (ElastiCache)** | Caché distribuida multifunción. | **1\. Caché de Metadatos de Libros:** Si el Usuario A leyó *Dune*, guardas la respuesta de OpenLibrary en Redis (book:isbn:9780441172719). Cuando otros 5.000 usuarios suban *Dune*, tu worker no llama a OpenLibrary, lee de Redis en 1 ms. **2\. Caché del Dashboard:** Guarda el JSON del Wrapped con TTL para lecturas instantáneas. **3\. Lock de Idempotencia:** Evita que dos workers procesen el mismo job\_id simultáneamente (SETNX).  |

### **3\. Patrones de Resiliencia y Manejo de Fallos**

Cuando dependes de APIs públicas gratuitas como **OpenLibrary** o **Google Books**, los errores 429 Too Many Requests y los *timeouts* están garantizados. Tu worker de Spring Boot (usando **Resilience4j** y configuraciones de **SQS**) se protege así:

* **Rate Limiter Distribuido:** OpenLibrary bloquea tu IP si haces 500 peticiones en 2 segundos. Aplicas un **Rate Limiter** (con Resilience4j o un *Token Bucket* en Redis) para limitar tus workers a, por ejemplo, máximo 5 peticiones por segundo hacia la API externa, priorizando siempre buscar primero en tu caché de Redis y en tu tabla local books de PostgreSQL.  
*   
* **Retry con Exponential Backoff \+ Jitter:** Si OpenLibrary devuelve un error temporal (503 Service Unavailable), Resilience4j reintenta 3 veces esperando tiempos crecientes más una variación aleatoria (*Jitter*: 1.2s, 2.8s, 6.1s) para que todos los workers no reintenten exactamente en el mismo milisegundo.  
*   
* **Circuit Breaker \+ Fallback (Degradación Elegante):** Si OpenLibrary se cae por completo durante una hora, el *Circuit Breaker* se abre (OPEN) tras detectar un 50% de fallos. En vez de abortar el CSV del usuario, entra el **Fallback**: guarda el libro con los datos básicos que ya venían en el CSV (título, autor, páginas, calificación) y marca un flag needs\_enrichment \= true para completar la portada y los géneros más tarde en segundo plano.  
*   
* **Dead Letter Queue (DLQ) para Fallos Parciales:** Si una fila del CSV o un lote específico está corrupto o falla tras varios intentos en la cola SQS principal (maxReceiveCount \= 3), SQS mueve automáticamente ese mensaje a una **DLQ (Cola de mensajes muertos)**. El resto de los libros del usuario se procesan con éxito, y tú puedes inspeccionar y reprocesar los mensajes de la DLQ sin bloquear la fila principal.

ARQUITECTURA: MOTOR DE "READING WRAPPED" (DATA-INTENSIVE & EVENT-DRIVEN)

flowchart TB  
    %% Estilos de nodos  
    classDef client fill:\#e1f5fe,stroke:\#0288d1,stroke-width:2px,color:\#01579b  
    classDef service fill:\#e8f5e9,stroke:\#388e3c,stroke-width:2px,color:\#1b5e20  
    classDef aws fill:\#fff3e0,stroke:\#f57c00,stroke-width:2px,color:\#e65100  
    classDef cache fill:\#ffebee,stroke:\#d32f2f,stroke-width:2px,color:\#b71c1c  
    classDef db fill:\#ede7f6,stroke:\#512da8,stroke-width:2px,color:\#311b92  
    classDef external fill:\#f3e5f5,stroke:\#7b1fa2,stroke-width:2px,color:\#4a148c  
    classDef fallback fill:\#fff8e1,stroke:\#fbc02d,stroke-width:2px,stroke-dasharray: 5 5,color:\#f57f17

    subgraph S1 \["1. INGESTA (Claim Check Pattern)"\]  
        direction TB  
        Client(\["Cliente Web / App"\]):::client  
        API\["API Spring Boot"\]:::service  
        S3\[("Amazon S3\<br/\>(Bucket Archivos Crudos)")\]:::aws

        Client \-- "(1a) Solicita permiso de subida" \--\> API  
        API \-- "(1b) Devuelve Presigned URL\<br/\>(válida 5 min)" \--\> Client  
        Client \-- "(1c) Sube archivo .CSV directo\<br/\>(sin pasar por RAM del backend)" \--\> S3  
    end

    subgraph S2 \["2. MENSAJERÍA Y DESACOPLAMIENTO (Competing Consumers)"\]  
        direction TB  
        SQS\[\["Amazon SQS: Cola Principal\<br/\>(reading-imports-queue)"\]\]:::aws  
        DLQ\[\["Amazon SQS: Dead Letter Queue (DLQ)\<br/\>(Aísla lotes corruptos)"\]\]:::aws

        S3 \-- "(2) Dispara evento s3:ObjectCreated" \--\> SQS  
        SQS \-. "Si falla 3 veces\<br/\>(maxReceiveCount \= 3)" .-\> DLQ  
    end

    subgraph S3\_PROC \["3. PROCESAMIENTO Y RESILIENCIA (Workers en Contenedores)"\]  
        direction TB  
        Worker\["Worker Spring Boot\<br/\>(ECS Fargate / Docker)"\]:::service  
        Lock{"Paso 3.1: Lock Idempotencia\<br/\>¿Hash SHA-256 activo?"}  
        CacheCheck{"Paso 3.2: Cache-Aside\<br/\>¿ISBN en Redis o tabla books?"}  
        Resilience\["Capa Resilience4j\<br/\>1. Rate Limiter (5 req/s)\<br/\>2. Retry \+ Exp. Backoff \+ Jitter\<br/\>3. Circuit Breaker"\]:::service  
        CBState{"Estado del\<br/\>Circuit Breaker"}  
        OpenLib(\["API Externa: OpenLibrary\<br/\>(Portadas / Géneros)"\]):::external  
        Fallback\["Fallback: Degradación Elegante\<br/\>Usa datos CSV \+ flag\<br/\>needs\_enrichment \= true"\]:::fallback

        SQS \-- "(3) Consume mensajes por lotes\<br/\>(Fan-out / Chunking)" \--\> Worker  
        Worker \--\> Lock  
        Lock \-- "SÍ (Duplicado concurrente)" \--\> Discard(\["Descarta ejecución"\]):::fallback  
        Lock \-- "NO (Adquiere Lock SETNX)" \--\> CacheCheck

        CacheCheck \-- "SÍ (Cache Hit \~1ms)" \--\> PersistNode  
        CacheCheck \-- "NO (Cache Miss)" \--\> Resilience  
        Resilience \--\> CBState

        CBState \-- "Circuito CLOSED (OK)" \--\> OpenLib  
        CBState \-- "Circuito OPEN (Caído / 429 / 503)" \--\> Fallback

        OpenLib \-- "Guarda metadatos" \--\> PersistNode  
        Fallback \--\> PersistNode  
    end

    subgraph S4 \["4. PERSISTENCIA E IDEMPOTENCIA DURA (Capa de Datos)"\]  
        direction TB  
        PersistNode(("Coordinador de\<br/\>Persistencia")):::service  
        Postgres\[("PostgreSQL (Amazon RDS)\<br/\>• user\_reads: UNIQUE (user\_id, book\_id, date\_read)\<br/\>• INSERT ... ON CONFLICT DO UPDATE (Upsert)\<br/\>• wrapped\_snapshots: JSONB pre-calculado")\]:::db  
        Redis\[("Redis (Amazon ElastiCache)\<br/\>• Locks SHA-256 (SETNX)\<br/\>• Caché libros (book:isbn:\*)\<br/\>• Lectura CQRS: wrapped:2026:user:{id} (\< 2ms)")\]:::cache

        PersistNode \-- "(4a) Escritura Transaccional\<br/\>e Idempotente" \--\> Postgres  
        PersistNode \-- "(4b) Calentamiento de Caché\<br/\>(CQRS Ligero con TTL)" \--\> Redis  
    end

    %% Relaciones transversales con Redis y Lectura del Cliente  
    Lock \-. "Consulta / Bloquea" .-\> Redis  
    CacheCheck \-. "Consulta ISBN" .-\> Redis  
    OpenLib \-. "Cachea libro" .-\> Redis  
    Client \== "Consulta Dashboard (\< 2ms)\<br/\>sin golpear PostgreSQL" \==\> Redis

### **Fase 1: Fundamentos de Redes, Linux y Sistemas Operativos**

Antes de tocar Docker o Kubernetes, es vital entender cómo interactúan las máquinas y los procesos.

* **Redes y Protocolos:**

  * Modelo OSI y TCP/IP.  
  * DNS (cómo funciona la resolución de nombres, registros A, CNAME).  
  * HTTP/HTTPS, certificados SSL/TLS y cómo viajan los paquetes.  
  * Conceptos de Proxies Inversos, Load Balancers (Balanceadores de carga) y firewalls.  
      
* **Linux (Entorno de Servidor):**

  * Uso de la terminal (comandos de navegación, permisos con chmod/chown).  
  * Gestión de procesos (ps, kill, top, htop).  
  * Monitoreo de red y puertos (netstat, ss, curl, telnet).  
  * Gestión de logs y variables de entorno.  
    

### **Fase 2: Contenedores y Virtualización (El estándar de la industria)**

Hoy en día, cualquier aplicación backend se empaqueta y se ejecuta en contenedores.

* **Docker:**

  * Concepto de contenedor vs. máquina virtual.  
  * Creación de imágenes optimizadas para Java (multi-stage builds, elección de imágenes base como JRE vs. JDK).  
  * Gestión de contenedores, volúmenes (persistencia de datos) y redes en Docker.  
  * Docker Compose para levantar entornos locales multicontenedor (ej. tu app Java \+ PostgreSQL \+ Redis).

1\. Contenedor vs. Máquina Virtual (MV)

Para entender por qué los contenedores revolucionaron la industria, hay que ver la diferencia fundamental en cómo aprovechan los recursos:

\* \*\*Máquina Virtual (MV):\*\* Es un sistema operativo completo empaquetado con tu aplicación. Corre sobre un \*\*Hypervisor\*\* (como VirtualBox o VMware). Cada MV necesita su propio kernel de sistema operativo, gigabytes de RAM y espacio en disco. Es pesada y lenta de arrancar.  
\* \*\*Contenedor (Docker):\*\* \*\*No virtualiza un sistema operativo completo, sino solo el entorno de ejecución.\*\* Todos los contenedores comparten el \*\*kernel del sistema operativo host\*\* (la máquina física o servidor donde corren).  
\* \*Resultado:\* Un contenedor arranca en segundos, pesa megabytes en lugar de gigabytes y consume muchos menos recursos.

\> \*\*En criollo para Java:\*\* Una MV es como alquilar un departamento amueblado entero para cada proyecto. Un contenedor es como llevar una mochila con exactamente las herramientas (tu JAR, tus librerías y el runtime de Java) que necesita tu app para correr en cualquier edificio.

\---

2\. Creación de imágenes optimizadas para Java (El \`Dockerfile\`)

Para empaquetar una app de Spring Boot, el mayor error de los devs juniors es usar imágenes gigantes de JDK. Aquí entran dos conceptos clave:

A. JRE vs. JDK en producción

\* \*\*JDK (Java Development Kit):\*\* Trae el compilador (\`javac\`), herramientas de depuración y todo lo necesario para \*desarrollar\* y compilar código. \*\*Pesa mucho y no debe ir a producción.\*\*  
\* \*\*JRE (Java Runtime Environment) o Jlink / Runtime Slim:\*\* Solo trae la máquina virtual de Java (JVM) necesaria para \*ejecutar\* el bytecode (\`java \-jar\`). Las imágenes basadas en Alpine Linux, Debian Slim o imágenes oficiales de Eclipse Temurin JRE son mucho más livianas y seguras.

B. Multi-stage builds (Compilación en múltiples etapas)

Esta es una técnica profesional para que tu imagen final de Docker no tenga basura. Se divide en dos fases dentro del mismo \`Dockerfile\`:

1\. \*\*Etapa de Build:\*\* Usa una imagen pesada con Maven/Gradle y el JDK completo para descargar dependencias y compilar el archivo \`.jar\`.  
2\. \*\*Etapa de Runtime (Final):\*\* Copia \*\*únicamente\*\* el \`.jar\` resultante a una imagen limpia, ligera y exclusiva con el JRE. El compilador y el código fuente se quedan en la etapa anterior y se descartan.

Ejemplo de un \`Dockerfile\` optimizado con \*multi-stage build\* para Spring Boot:

\`\`\`dockerfile  
\# \--- ETAPA 1: Compilar la aplicación \---  
FROM maven:3.9-eclipse-temurin-17 AS builder  
WORKDIR /app  
\# Copiamos los archivos de configuración de Maven y el código fuente  
COPY pom.xml .  
COPY src ./src  
\# Compilamos el proyecto generando el JAR (saltando tests para agilizar)  
RUN mvn clean package \-DskipTests

\# \--- ETAPA 2: Ejecutar la aplicación de forma ligera \---  
FROM eclipse-temurin:17-jre-alpine  
WORKDIR /app  
\# Copiamos solo el JAR compilado desde la etapa anterior  
COPY \--from=builder /app/target/mi-app-spring.jar app.jar

\# Puerto en el que corre Spring Boot  
EXPOSE 8080

\# Comando para ejecutar la aplicación  
ENTRYPOINT \["java", "-jar", "app.jar"\]

3\. Gestión de Contenedores, Volúmenes y Redes

Una vez que tienes tu imagen, manejas su ciclo de vida con comandos de Docker:

\* \*\*Contenedores:\*\*  
\* \`docker build \-t mi-app-java .\` (Construye la imagen).  
\* \`docker run \-p 8080:8080 mi-app-java\` (Ejecuta el contenedor mapeando el puerto 8080 de tu PC al puerto 8080 del contenedor).  
\* \`docker ps\` (Mide qué contenedores están corriendo).

\* \*\*Volúmenes (Persistencia de datos):\*\*  
\* Los contenedores son efímeros (si los borras, los datos internos desaparecen). Si quieres que una base de datos guarde la información en tu disco duro físico, usas \*\*Volúmenes\*\* (\`-v mi\_volumen:/var/lib/postgresql/data\`).

\* \*\*Redes (Networks):\*\*  
\* Docker permite crear redes virtuales aisladas. Si creas una red (\`docker network create mi-red\`), los contenedores dentro de ella pueden comunicarse entre sí usando sus nombres como si fueran dominios (ej. tu app Java puede apuntar a la URL \`jdbc:postgresql://mi-postgres:5432/mydb\` en lugar de una IP fija).

\---

\#\#\# 4\. Docker Compose (Tu app Java \+ PostgreSQL \+ Redis)

En el mundo real, tu app de Spring Boot nunca corre sola: necesita una base de datos, una caché, etc. Levantar todo eso con comandos largos de \`docker run\` es insostenible.

Para eso existe \*\*Docker Compose\*\*, un archivo \`docker-compose.yml\` donde describes toda tu infraestructura local en código YAML y la levantas con \*\*un solo comando\*\* (\`docker compose up \-d\`).

Ejemplo de un \`docker-compose.yml\` completo para desarrollo:

\`\`\`yaml  
version: '3.8'

services:  
  app:  
    build: .  
    ports:  
      \- "8080:8080"  
    environment:  
      \- SPRING\_DATASOURCE\_URL=jdbc:postgresql://postgres:5432/mi\_db  
      \- SPRING\_DATASOURCE\_USERNAME=postgres  
      \- SPRING\_DATASOURCE\_PASSWORD=secreto  
    depends\_on:  
      \- postgres  
      \- redis

  postgres:  
    image: postgres:15-alpine  
    environment:  
      POSTGRES\_DB: mi\_db  
      POSTGRES\_USER: postgres  
      POSTGRES\_PASSWORD: secreto  
    ports:  
      \- "5432:5432"  
    volumes:  
      \- pgdata:/var/lib/postgresql/data

  redis:  
    image: redis:alpine  
    ports:  
      \- "6379:6379"

volumes:  
  pgdata:

Para que tu aplicación Java y una base de datos funcionen juntas y se comuniquen sin perder información, Docker provee un ecosistema de **6 componentes fundamentales**. Si la **Imagen** es la plantilla estática, estas son las demás piezas que le dan vida al sistema:

**1\. Contenedores (Containers) — La ejecución en vivo** Es la instancia en ejecución de una imagen. Cuando levantas tu arquitectura, creas **dos contenedores separados**: uno a partir de la imagen de tu app Java y otro a partir de la imagen de PostgreSQL. Cada contenedor funciona como un proceso aislado con su propio sistema de archivos, memoria y CPU asignada.

**2\. Redes (Networks) — El cableado virtual y DNS interno** Por defecto, los contenedores están aislados y no se ven entre sí. El componente de **Docker Network** crea una red virtual privada donde conectas el contenedor de tu app y el de tu base de datos.

* **Lo mejor para desarrolladores:** Docker incluye un **servidor DNS interno automático**. Esto significa que tu aplicación Spring Boot no necesita saber la dirección IP cambiante del contenedor de la base de datos; simplemente se conecta usando el nombre del servicio (por ejemplo: jdbc:postgresql://mi-postgres:5432/midb).  
* 

**3\. Volúmenes (Volumes) — El disco duro persistente** Los contenedores son **efímeros**: si detienes y eliminas el contenedor de tu base de datos, todas las tablas y registros que guardaste adentro se borran para siempre.

* **La solución:** Un **Volumen** es un espacio de almacenamiento que vive en tu máquina física (fuera del contenedor), pero que se "enchufa" a una carpeta interna del contenedor (como /var/lib/postgresql/data). Así, aunque destruyas el contenedor de PostgreSQL y levantes uno nuevo con otra versión, tus datos siguen intactos.  
* 

**4\. Docker Daemon y Docker CLI — El motor y el control remoto**

* **Docker Daemon (**dockerd**):** Es el servicio que corre en segundo plano en tu sistema operativo. Es el "cerebro" encargado de construir las imágenes, encender los contenedores, asignar las redes y gestionar los volúmenes.  
*   
* **Docker CLI (**docker**):** Es la herramienta de línea de comandos que usas en tu terminal para darle órdenes al Daemon (cuando escribes docker run, docker ps, etc.).  
* 

**5\. Docker Registry (ej. Docker Hub / AWS ECR) — El almacén en la nube** Es el repositorio donde se guardan y distribuyen las imágenes. Cuando necesitas PostgreSQL, no lo instalas a mano: el Docker Daemon va al **Registry** oficial (Docker Hub), descarga la plantilla (postgres:15-alpine) y la guarda en tu máquina. En el trabajo o en AWS, subirás las imágenes de tus apps Java a un Registry privado (como Amazon ECR) para que los servidores de producción las descarguen desde ahí.

**6\. Docker Compose — El director de orquesta local** En lugar de crear la red, crear el volumen, levantar la base de datos y levantar tu app tirando 4 o 5 comandos complejos por separado en la terminal, **Docker Compose** te permite declarar todos esos componentes juntos en un solo archivo (docker-compose.yml). Con un solo comando (docker compose up), levanta toda tu arquitectura conectada en segundos.

### **¿Cómo interactúan todos al levantar tu App \+ Base de Datos?**

En el siguiente diagrama interactivo puedes hacer clic en cada componente para inspeccionar su rol exacto en tu arquitectura Java y usar los botones de flujo para ver cómo viajan los datos desde la imagen hasta el disco duro:

### **Resumen del flujo en 4 pasos:**

1. **Docker Compose** lee tu configuración y le pide al **Daemon** que arme el entorno.  
2.   
3. El **Daemon** busca las **Imágenes** (si no tienes la de Postgres, la baja del **Registry**).  
4.   
5. Se crea una **Red** virtual y se encienden los dos **Contenedores** adentro de ella para que hablen entre sí.  
6.   
7. Al contenedor de la base de datos se le conecta un **Volumen** para que todo lo que tu app Java guarde por JPA/Hibernate quede grabado en el disco duro real.

### **Fase 3: Cloud Computing e Infraestructura como Código (IaC)**

El paso final es llevar todo esto a la nube y aprender a automatizarlo.

* **Conceptos de Cloud (Elige una, preferiblemente AWS por cuota de mercado):**  
  * Compute (Instancias EC2, contenedores en ECS o EKS).  
  * Almacenamiento (S3, EBS).  
  * Redes en la nube (VPCs, Subnets públicas/privadas, Security Groups).  
      
* **Infraestructura como Código (IaC):**  
    
  * **Terraform:** La herramienta estándar para definir infraestructura mediante código en lugar de hacer clicks en la consola.  
      
* **Orquestación con Kubernetes (K8s):**  
    
  * Pods, Deployments, Services, Ingress.  
  * ConfigMaps y Secrets (cómo manejan la configuración las apps Java).  
  * Health checks (liveness y readiness probes).


La **Fase 4: Cloud Computing, Infraestructura como Código (Terraform) y Kubernetes** es el eslabón final de tu ruta. Si en la Fase 2 aprendiste a empaquetar tu código Java en un contenedor y en la Fase 3 a diseñar cómo se comunican varias piezas sin caerse, en la Fase 4 aprendes **dónde viven esas piezas en el mundo real y cómo automatizar su creación sin tocar un solo botón manual**.

Esta fase desmitifica por completo la "herramienta interna mágica" de tu trabajo: aquí verás exactamente qué hace esa herramienta por detrás cuando presionas *Deploy*.

### **1\. Cloud Computing (AWS) y Redes en la Nube**

Cuando llevas tu arquitectura (como el proyecto *Reading Wrapped*) a AWS, no tiras los contenedores y las bases de datos sueltos en internet. Primero construyes un centro de datos virtual privado y aislado llamado **VPC (Virtual Private Cloud)**.

**A. Anatomía de una Red en AWS (VPC)**

* **VPC:** Es tu red privada completa en la nube (por ejemplo, con el rango de IPs 10.0.0.0/16). Nadie desde fuera puede entrar a menos que tú abras una puerta.  
*   
* **Subnets Públicas vs. Subnets Privadas:**  
* 

  * **Subnet Pública:** Tiene salida directa a internet a través de un **Internet Gateway (IGW)**. Aquí **solo** colocas los **Load Balancers (ALB)**. Nunca pones tu base de datos ni tus contenedores Java directamente aquí.  
  *   
  * **Subnet Privada:** No tiene IP pública; nadie desde internet puede conectarse directamente a ella. Aquí viven tus **contenedores Java (ECS/EKS)**, tu **PostgreSQL (RDS)** y tu **Redis (ElastiCache)**. Si tus contenedores necesitan salir a internet (por ejemplo, para consultar la API de *OpenLibrary*), salen a través de un **NAT Gateway** ubicado en la subnet pública.  
  *   
* **Security Groups (Firewalls a nivel de recurso):** Es la regla de seguridad más importante en AWS. Se configuran encadenados:  
* 

  * El *Security Group* del **Load Balancer** acepta tráfico en el puerto 443 (HTTPS) desde cualquier IP (0.0.0.0/0).  
  *   
  * El *Security Group* de tu **App Spring Boot** acepta tráfico en el puerto 8080 **únicamente si viene del Security Group del Load Balancer**.  
  *   
  * El *Security Group* de **PostgreSQL (RDS)** acepta tráfico en el puerto 5432 **únicamente si viene del Security Group de tu App Spring Boot**.  
  * 

**B. IAM (Identity and Access Management) — Cero contraseñas en código** En lugar de poner un AWS\_ACCESS\_KEY y un AWS\_SECRET\_KEY quemados en tu application.properties para que tu app pueda leer de S3 o de SQS, en AWS usas **IAM Roles**. Le asignas un Rol al contenedor de tu app Java que dice: *"Este contenedor tiene permiso de hacer* s3:GetObject *sobre el bucket de CSVs y* sqs:ReceiveMessage *sobre la cola"*. El SDK de AWS en Java detecta el permiso automáticamente en memoria sin usar contraseñas.

### **2\. Infraestructura como Código (IaC) con Terraform**

Crear una VPC, 4 subredes, un RDS de PostgreSQL, una cola SQS y los permisos IAM haciendo clic en la consola web de AWS (*ClickOps*) toma horas, es propenso a errores humanos y es imposible de replicar igual en los entornos de dev, staging y prod.

**Terraform** resuelve esto permitiéndote declarar tu infraestructura en archivos de texto (.tf) usando el lenguaje HCL. Es literalmente **el** pom.xml **o el** docker-compose.yml**, pero para servidores y servicios reales de la nube**.

**Los 3 conceptos clave de Terraform:**

1. **Declarativo, no Imperativo:** Tú no programas un script que diga *"crea una base de datos; si ya existe, cámbiale la RAM"*. Tú escribes el estado final que deseas (instance\_class \= "db.t4g.micro"), y Terraform calcula sola la diferencia entre lo que hay en tu código y lo que existe en AWS.  
2.   
3. **El Estado (**terraform.tfstate**):** Es un archivo JSON donde Terraform lleva el registro exacto de qué recursos reales de AWS corresponden a tu código. En equipos de trabajo, este archivo se guarda en un bucket S3 remoto para que todos los desarrolladores compartan la misma foto de la infraestructura.  
4.   
5. **El Ciclo de Vida (3 comandos):**  
6. 

   * terraform init: Descarga los plugins necesarios (por ejemplo, el proveedor de AWS).  
   *   
   * terraform plan: Hace una simulación en seco y te muestra en pantalla: *"Voy a crear 1 cola SQS, modificar 1 Security Group y destruir 0 recursos"*.  
   *   
   * terraform apply: Llama a las APIs de AWS y construye todo en minutos. (Y cuando terminas de estudiar, tiras terraform destroy y borra absolutamente todo para que no te cobren ni un centavo).  
   * 

Así de limpio se ve crear tu cola principal y tu Dead Letter Queue en Terraform:

Terraform

```

# 1. Creamos la Dead Letter Queue (DLQ)
resource "aws_sqs_queue" "reading_wrapped_dlq" {
  name = "reading-imports-dlq"
}

# 2. Creamos la Cola Principal conectada a la DLQ tras 3 fallos
resource "aws_sqs_queue" "reading_wrapped_queue" {
  name                       = "reading-imports-queue"
  visibility_timeout_seconds = 60

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.reading_wrapped_dlq.arn
    maxReceiveCount     = 3
  })


```

### **3\. Orquestación de Contenedores con Kubernetes (K8s)**

Docker Compose es excelente para tu notebook, pero en producción necesitas que tus contenedores corran repartidos en múltiples servidores físicos, que si un contenedor Java muere por un OutOfMemoryError se levante otro solo, y que si hay un pico de tráfico se multipliquen las réplicas sin tirar las conexiones activas. Eso hace un **Orquestador** como **Kubernetes (EKS en AWS)** o su alternativa más sencilla nativa de AWS, **Amazon ECS**.

En Kubernetes no manejas contenedores sueltos; manejas **6 objetos declarativos en archivos YAML**:

| Objeto de K8s | Qué es en lenguaje Java / Backend |
| :---- | :---- |
| **Pod** | La unidad mínima. Envuelve a tu contenedor de Spring Boot y le asigna una IP interna única. Los Pods son efímeros: mueren y nacen todo el tiempo con IPs nuevas. |
| **Deployment** | El controlador que vigila tus Pods. Le dices replicas: 3 e image: mi-app-java:1.2. Si un nodo se apaga, el Deployment crea el Pod faltante en otro servidor automáticamente, y gestiona despliegues sin caída (*Rolling Updates*). |
| **Service** | Como los Pods cambian de IP cada vez que se reinician, el **Service** pone una IP fija y un nombre DNS interno delante de tus 3 Pods, balanceando la carga entre ellos. |
| **Ingress** | Es la puerta de entrada HTTP/HTTPS desde el exterior (se conecta con el Load Balancer de AWS) y enruta el tráfico según la URL (ej. \[api.miapp.com/wrapped\](https\://api.miapp.com/wrapped) va al Service de tu app). |
| **ConfigMap y Secret** | Donde guardas tus variables de entorno (URLs de base de datos, propiedades de Spring) y credenciales sensibles para inyectarlas en el contenedor sin meterlas dentro de la imagen de Docker. |
| **Probes (Liveness y Readiness)** | Conectadas a **Spring Boot Actuator** (/actuator/health/liveness y /actuator/health/readiness). **Readiness** le avisa a K8s cuándo Spring Boot terminó de levantar el contexto (que suele tardar 5-15 segundos) para no mandarle tráfico antes de tiempo; **Liveness** reinicia el Pod si la JVM se queda colgada en un deadlock. |

**Pipeline de CI/CD (GitHub Actions) — Tu propio "Botón Mágico"** Para reemplazar de verdad a la herramienta interna de tu trabajo, el broche de oro es automatizar el despliegue. Aprender a crear un archivo `.github/workflows/deploy.yml` en **GitHub Actions** para que, cada vez que hagas `git push` a la rama `main`:

1. Corra tus tests de Java (`mvn test`).  
2. Construya la imagen de Docker optimizada (*multi-stage*) y la suba al Registry.  
3. Despliegue la nueva versión automáticamente.

**¿Cómo pasamos a la acción? El Orden de Construcción (En 4 Sprints)**

Para no abrumarte queriendo configurar Kubernetes, Terraform y Spring Boot el mismo día, los arquitectos construyen de adentro hacia afuera:

1. **Sprint 1 (Entorno Local 100% Dockerizado):** Armamos el `docker-compose.yml` con PostgreSQL, Redis y LocalStack (S3 \+ SQS). Sin tocar la nube todavía.  
2. **Sprint 2 (Esqueleto Spring Boot \+ Ingesta):** Creamos el proyecto Java con las dependencias exactas (`Spring Cloud AWS`, `Data JPA`, `Data Redis`, `Resilience4j`), generamos la *Presigned URL* hacia el S3 local y disparamos el evento a SQS.  
3. **Sprint 3 (El Worker Resiliente e Idempotente):** Programamos el consumidor de SQS que lee el CSV, consulta Redis/OpenLibrary con *Circuit Breaker* y guarda en PostgreSQL con *Upsert*.  
4. **Sprint 4 (Empaquetado, CI/CD y Despliegue Cloud):** Creamos el `Dockerfile` multi-stage, escribimos el script de Terraform y lo subimos a AWS.

Para construir una arquitectura sólida sin sobre-ingeniería innecesaria, el diseño de \*\*"Reading Wrapped"\*\* se divide en un alcance funcional claro (MVP), un contrato de API desacoplado, un modelo de datos idempotente y una estructura modular en Spring Boot.

\---

\#\#\# 1\. Alcance Funcional (Features del MVP)

El sistema se divide en cuatro módulos funcionales que justifican cada pieza de infraestructura que vas a aprender:

\* \*\*Módulo 1: Ingesta Asíncrona e Idempotente (CSV Upload)\*\*  
\* Solicitud de subida para archivos \`.csv\` de Goodreads o StoryGraph.  
\* Validación de duplicados por huella digital del archivo (\`SHA-256\`) para evitar reprocesar un archivo idéntico que ya está en curso.  
\* Seguimiento en tiempo real del estado de la importación (\`PENDING\`, \`PROCESSING\`, \`COMPLETED\`, \`PARTIAL\_SUCCESS\`, \`FAILED\`) con porcentaje de avance.

\* \*\*Módulo 2: Pipeline de Enriquecimiento de Datos (Background Worker)\*\*  
\* Parseo en streaming del CSV (extracción de ISBN, título, autor, páginas, fecha de lectura y calificación).  
\* Enriquecimiento contra la API de \*\*OpenLibrary\*\* (con caché en Redis y protección mediante \*Rate Limiter\* \+ \*Circuit Breaker\*) para obtener \*\*géneros literarios, portada oficial y año de publicación original\*\*, datos que no vienen completos en el CSV de Goodreads.  
\* Manejo de fallos parciales: si 495 libros se procesan bien y 5 tienen ISBNs corruptos, el job termina en \`PARTIAL\_SUCCESS\` y registra los errores sin abortar el lote completo.

\* \*\*Módulo 3: Motor de Estadísticas y "Wrapped" Anual\*\*  
\* \*\*Volumen y Ritmo:\*\* Total de libros y páginas leídas en el año, promedio de páginas por día y libro más largo/más corto.  
\* \*\*Rachas y Estacionalidad:\*\* Mes más lector, distribución por trimestres y racha de meses consecutivos leyendo.  
\* \*\*Perfil y Arquetipo Lector:\*\* Top 5 géneros, Top 3 autores más leídos, discrepancia de rating (tu calificación promedio vs. el promedio global) y asignación de una personalidad lectora (ej. \*"Explorador de Ciencia Ficción"\*, \*"Devorador de Tochos"\* si el promedio supera las 500 páginas).

\* \*\*Módulo 4: Tarjeta Compartible (Shareable Snapshot)\*\*  
\* Generación de un enlace público único de solo lectura (\`/share/{share\_token}\`) cacheado en Redis para que el usuario comparta su resumen anual sin exponer su cuenta ni golpear la base de datos.

\---

\#\#\# 2\. Diseño de la API REST (Contratos HTTP)

Como el procesamiento de 500 libros toma varios segundos o minutos (por los límites de velocidad de la API externa), la API usa el patrón \*\*Asynchronous Request-Reply\*\*:

\| Método \| Endpoint \| Propósito \| Respuesta Clave \|  
\| \--- \| \--- \| \--- \| \--- \|  
\| \`POST\` \| \`/api/v1/imports/presigned-url\` \| Recibe nombre y hash \`SHA-256\` del CSV. Crea el registro del job y devuelve la URL temporal de S3. \| \`201 Created\` (\`jobId\`, \`uploadUrl\`, \`expiresIn: 300\`) \|  
\| \`GET\` \| \`/api/v1/imports/{jobId}/status\` \| Permite al cliente consultar el progreso del worker mientras se procesa el CSV en segundo plano. \| \`200 OK\` (\`status: "PROCESSING"\`, \`processedBooks: 320\`, \`totalBooks: 500\`, \`failedCount: 2\`) \|  
\| \`GET\` \| \`/api/v1/wrapped/{year}\` \| Devuelve el JSON pre-calculado con todas las estadísticas y el arquetipo del año solicitado (leído desde Redis/JSONB). \| \`200 OK\` (Objeto completo de métricas listos para renderizar) \|  
\| \`POST\` \| \`/api/v1/wrapped/{year}/share\` \| Genera o recupera el token público para compartir las tarjetas de ese año. \| \`200 OK\` (\`shareUrl\`, \`shareToken\`) \|

\---

\#\#\# 3\. Modelo de Datos Relacional (PostgreSQL) y Claves de Redis

El esquema en PostgreSQL necesita solo \*\*4 tablas principales\*\* diseñadas para soportar concurrencia e idempotencia:

\`\`\`text  
\+-----------------------------------------------------------------------+  
\| 1\. import\_jobs (Control de estado y trazabilidad de cada subida)      \|  
\+-----------------------------------------------------------------------+  
\| id (UUID, PK)                                                         \|  
\| user\_id (UUID, Indexed)                                               \|  
\| file\_sha256 (VARCHAR(64)) \-\> Evita procesar el mismo archivo en vuelo \|  
\| s3\_key (VARCHAR)          \-\> Ruta del archivo en el bucket S3         \|  
\| status (VARCHAR)          \-\> PENDING \| PROCESSING \| COMPLETED \| FAILED\|  
\| total\_rows (INT) / processed\_rows (INT) / failed\_rows (INT)           \|  
\| error\_details (JSONB)     \-\> Lista de filas que fueron a la DLQ       \|  
\| created\_at / completed\_at (TIMESTAMP)                                 \|  
\+-----------------------------------------------------------------------+  
                                   \|  
                                   v  
\+-----------------------------------------------------------------------+  
\| 2\. books (Catálogo global compartido entre todos los usuarios)        \|  
\+-----------------------------------------------------------------------+  
\| id (UUID, PK)                                                         \|  
\| isbn13 (VARCHAR(13), UNIQUE) \-\> Clave natural de búsqueda             \|  
\| title (VARCHAR) / author (VARCHAR) / page\_count (INT)                 \|  
\| genres (TEXT\[\]) / cover\_url (VARCHAR) / publish\_year (INT)            \|  
\| needs\_enrichment (BOOLEAN)   \-\> true si OpenLibrary estaba caído      \|  
\+-----------------------------------------------------------------------+  
                                   \|  
                                   v  
\+-----------------------------------------------------------------------+  
\| 3\. user\_reads (Historial de lectura con Idempotencia Dura)            \|  
\+-----------------------------------------------------------------------+  
\| id (UUID, PK)                                                         \|  
\| user\_id (UUID)                                                        \|  
\| book\_id (UUID, FK \-\> books.id)                                        \|  
\| date\_read (DATE)                                                      \|  
\| user\_rating (INT)            \-\> 1 a 5 estrellas                       \|  
\| pages\_read (INT)                                                      \|  
\| \* CONSTRAINT uk\_user\_book\_date UNIQUE (user\_id, book\_id, date\_read) \* \|  
\+-----------------------------------------------------------------------+  
                                   \|  
                                   v  
\+-----------------------------------------------------------------------+  
\| 4\. wrapped\_snapshots (Vista pre-calculada lista para lectura rápida)  \|  
\+-----------------------------------------------------------------------+  
\| id (UUID, PK)                                                         \|  
\| user\_id (UUID) / year (INT)  \-\> UNIQUE (user\_id, year)                \|  
\| share\_token (VARCHAR, UNIQUE)                                         \|  
\| metrics\_payload (JSONB)      \-\> Estadísticas anuales completas        \|  
\| updated\_at (TIMESTAMP)                                                \|  
\+-----------------------------------------------------------------------+

\`\`\`

\*\*Estructura de Claves en Redis:\*\*

\* \`book:isbn:{isbn13}\` (TTL: 30 días) — Guarda el JSON con portada y géneros traídos de OpenLibrary.  
\* \`import:lock:{userId}:{fileSha256}\` (TTL: 10 min) — Lock distribuido para evitar que dos instancias procesen el mismo CSV a la vez.  
\* \`wrapped:{userId}:{year}\` (TTL: 24 horas) — Caché directa del payload \`JSONB\` para que el dashboard cargue en menos de 2 milisegundos.

\---

\#\#\# 4\. Diseño del Servicio en Spring Boot (¿Uno o varios proyectos?)

Un error común al aprender infraestructura es crear 4 repositorios de microservicios distintos desde el día uno y perderse configurando builds. La práctica recomendada es construir una \*\*única base de código (Monolito Modular)\*\* que se empaqueta en un solo \`.jar\` (y una sola imagen Docker), pero que puede correr con perfiles o roles separados en producción (\`api\` vs. \`worker\`):

\`\`\`text  
src/main/java/com/tuusuario/readingwrapped/  
 ├── ingestion/       \# Controlador Presigned URL, listener de eventos S3/SQS y parser CSV  
 ├── catalog/         \# Cliente HTTP hacia OpenLibrary (con Resilience4j), caché Redis y entidad Book  
 ├── analytics/       \# Cálculo de rachas, arquetipos lectores y generación del JSONB del Wrapped  
 └── shared/          \# Configuración de AWS (S3, SQS), Redis, manejo global de errores y Tracing

\`\`\`

Una vez que el MVP funciona de punta a punta, evolucionar **"Reading Wrapped"** hacia una **Fase 2 y Fase 3 de producto** te permite incorporar patrones de sistemas distribuidos de nivel Senior/Staff Architect.

### **1\. Notificaciones en Tiempo Real (Adiós al Polling HTTP)**

En el MVP, el cliente consulta GET /api/v1/imports/{jobId}/status cada 2 segundos para saber si terminó el CSV (*Polling*). Cuando tienes miles de usuarios, eso satura tu API innecesariamente.

* **Qué agregar:** **Server-Sent Events (SSE)** o **WebSockets** combinados con **Redis Pub/Sub**.  
*   
* **El desafío de arquitectura:** Si tienes 3 contenedores de tu API corriendo detrás de un Load Balancer, el Usuario A está conectado por SSE al **Contenedor 1**, pero el CSV lo termina de procesar el **Worker 3**. El Worker 3 publica un evento en un canal de **Redis Pub/Sub** (import-progress), el Contenedor 1 lo escucha y le empuja la barra de progreso en vivo (45%... 80%... 100%) al navegador del usuario sin que este haga ni una sola petición extra.  
* 

### **2\. Motor de Recomendaciones Semánticas y "Lector Gemelo" (pgvector \+ IA)**

En lugar de recomendar libros solo por "mismo autor o género", puedes analizar el patrón de gustos del usuario.

* **Qué agregar:** Búsqueda vectorial con la extensión pgvector dentro de tu mismo PostgreSQL y generación de *embeddings* (usando **Amazon Bedrock** o una API de LLMs).  
*   
* **El desafío de arquitectura:**  
* 

  * **Recomendación por Embeddings:** Cada libro enriquecido guarda un vector matemático de su sinopsis y temática en una columna VECTOR(1536) en PostgreSQL. Calculas el "vector promedio" de los libros que el usuario calificó con 5 estrellas y haces una consulta de similitud de coseno (\<=\>) en milisegundos para recomendarle sus próximas lecturas.  
  *   
  * **Match de "Alma Gemela Lectora" (Collaborative Filtering):** Comparar el vector anual de un usuario contra otros usuarios para mostrarle en su Wrapped: *"Tu perfil lector coincide un 94% con @usuarioX; ambos leyeron estos 4 libros en otoño"*.  
  * 

### **3\. Renderizado Server-Side de Tarjetas para Redes Sociales (Workers Políglotas)**

El MVP devuelve un JSON para que el frontend dibuje las tarjetas, pero cuando alguien comparte un link en WhatsApp, X (Twitter) o Instagram Stories, necesitas generar un archivo de imagen físico (.png o .webp dinámico con OpenGraph) con el diseño del Wrapped.

* **Qué agregar:** Un **microservicio o función AWS Lambda dedicada a renderizado de imágenes** conectada por eventos.  
*   
* **El desafío de arquitectura:** Generar imágenes complejas en Java puro (Graphics2D) es tedioso. Aquí aprendes **arquitectura políglota**: cuando tu worker de Spring Boot termina de calcular el Wrapped, publica un evento WrappedCalculatedEvent en **SNS / EventBridge**. Una función **AWS Lambda en Node.js** (usando *Satori* o *Puppeteer*) escucha ese evento, genera la imagen en alta resolución, la guarda en un bucket **S3 público detrás de un CDN (Amazon CloudFront)** y actualiza la URL en la base de datos.  
* 

### **4\. Sincronización Continua y Patrón Outbox (Transactional Outbox Pattern)**

En lugar de que el usuario suba un CSV una sola vez a fin de año, permitir conectar cuentas o recibir actualizaciones durante todo el año sin riesgo de inconsistencias entre PostgreSQL y las colas de mensajes.

* **Qué agregar:** **Transactional Outbox Pattern** \+ **Change Data Capture (CDC)** o **Apache Kafka**.  
*   
* **El desafío de arquitectura:** ¿Qué pasa si tu aplicación guarda un dato en PostgreSQL, pero justo un milisegundo antes de enviar el mensaje a SQS/Kafka se corta la luz del contenedor? La base de datos quedó actualizada, pero el evento nunca salió (inconsistencia distribuida). Con el patrón **Outbox**, guardas el libro y el evento en una tabla outbox\_events dentro de la **misma transacción SQL (**@Transactional**)**, y un proceso separado (un *poller* o *Debezium*) garantiza que el mensaje llegue a la cola sí o sí.  
* 

### **5\. Multi-Región, CDN y Seguridad Avanzada (Rate Limiting en el Borde)**

Cuando el link compartible (/share/{token}) de un usuario se vuelve viral en redes sociales:

* **Qué agregar:** **AWS CloudFront (CDN)** \+ **AWS WAF (Web Application Firewall)** \+ **Bucket4j** en Spring Boot.  
*   
* **El desafío de arquitectura:** Cachear las respuestas de los perfiles públicos directamente en los servidores de borde de CloudFront (por ejemplo, en el nodo de Buenos Aires o São Paulo) para que el tráfico viral ni siquiera llegue a tus contenedores de Spring Boot, y aplicar límites de peticiones por IP (*Rate Limiting*) en tu API para evitar que bots raspen (*scraping*) tu catálogo de libros.

### **Hoja de Ruta Post-MVP (Por nivel de impacto en tu CV)**

| Etapa | Funcionalidad de Producto | Qué aprendes de Arquitectura / Infraestructura |
| :---- | :---- | :---- |
| **V1.5** | Barra de progreso en vivo al importar el CSV | **SSE (Server-Sent Events)** \+ **Redis Pub/Sub** entre múltiples réplicas |
| **V2.0** | Generador de imágenes PNG/Stories compartibles | **EventBridge / SNS (Fan-out)** \+ **AWS Lambda** \+ **CloudFront CDN** |
| **V2.5** | Recomendador IA y "Alma Gemela Lectora" | **PostgreSQL** pgvector \+ Índices HNSW \+ **Amazon Bedrock** |
| **V3.0** | Garantía cero pérdida de eventos y Auditoría | **Transactional Outbox Pattern** \+ **Kafka** \+ Observabilidad con **OpenTelemetry** |

Aquí tienes el documento de especificación técnica (\*\*Architecture Decision Record \- ADR\*\*) listo para copiar y guardar en la documentación de tu proyecto (por ejemplo, como \`FRONTEND\_ARCHITECTURE.md\`).

\---  
Esta \*\*Especificación Técnica de Diseño de Software (SDD / Technical Spec)\*\* unifica la arquitectura Frontend PWA, el Backend Java Event-Driven y la infraestructura Cloud en un único documento de ingeniería ejecutable (\`TECHNICAL\_SPEC.md\`), detallando contratos JSON exactos, reglas de negocio, configuraciones de resiliencia y esquemas de datos listos para codificar.

\---

\#\# 1\. Visión General y Topología del Sistema

\*\*Reading Wrapped\*\* es una plataforma \*data-intensive\* y orientada a eventos que procesa historiales de lectura en formato CSV (Goodreads, StoryGraph, Kindle) de manera asíncrona, enriquece metadatos contra APIs públicas de forma resiliente y genera resúmenes anuales interactivos tipo "Stories".

\#\#\# 1.1 Diagrama de Topología End-to-End (Producción en AWS)

\`\`\`text  
\[ Cliente Mobile PWA / Web (React \+ Vite) \]  
                     \|  
                     \| HTTPS (443) \- Dominio Único  
                     v  
\+-------------------------------------------------------------------------+  
\| Amazon CloudFront (CDN Global \+ Terminación SSL/TLS \+ OAC)              \|  
\+-------------------------------------------------------------------------+  
        \|                                               \|  
        \| Comportamiento 1: Default (/\*)                \| Comportamiento 2: (/api/\*)  
        v                                               v  
\+-------------------------------+       \+---------------------------------+  
\| Amazon S3 (Bucket Frontend)   \|       \| Subnet Pública (VPC)            \|  
\| \- Artefactos: dist/           \|       \| \[ Application Load Balancer \]   \|  
\| \- Cache-Control: inmutable    \|       \+---------------------------------+  
\+-------------------------------+                       \|  
                                                        \| HTTP (8080) \- SG Restringido  
        \+-----------------------------------------------+  
        \|  
        v  
\+-------------------------------------------------------------------------+  
\| Subnet Privada de Cómputo (Amazon ECS Fargate / Kubernetes)             \|  
\|                                                                         \|  
\|  \+---------------------------------+  \+------------------------------+  \|  
\|  \| Spring Boot (Perfil: API)       \|  \| Spring Boot (Perfil: WORKER) \|  \|  
\|  \| \- Genera Presigned URLs         \|  \| \- @SqsListener (Virtual Thr) \|  \|  
\|  \| \- Sirve /status y /wrapped      \|  \| \- Streaming CSV Parser       \|  \|  
\|  \+---------------------------------+  \| \- Resilience4j \-\> OpenLibrary\|  \|  
\|                   \|                   \+------------------------------+  \|  
\+-------------------\|-----------------------------------\|-----------------+  
                    \|                                   \|  
        \+-----------+-----------------------------------+-----------+  
        \|                           \|                               \|  
        v (Puerto 443 vía VPC Ep)   v (Puerto 6379\)                 v (Puerto 5432\)  
\+---------------+         \+-------------------+           \+-------------------+  
\| S3 (Ingesta)  \|         \| Subnet de Datos   \|           \| Subnet de Datos   \|  
\| \+ SQS \+ DLQ   \|         \| \[ Redis 7 Cache \] \|           \| \[ PostgreSQL 16 \] \|  
\+---------------+         \+-------------------+           \+-------------------+

\`\`\`

\---

\#\# 2\. Especificación de Contratos de API (OpenAPI / JSON Schemas)

Todas las rutas expuestas por el perfil \`api\` de Spring Boot utilizan el prefijo \`/api/v1\` y devuelven errores estandarizados bajo el estándar \*\*RFC 7807 (\`ProblemDetail\`)\*\*.

\#\#\# 2.1 \`POST /api/v1/imports/presigned-url\`

Valida la idempotencia en vuelo, registra el trabajo de importación y emite una URL prefirmada de S3 para subida directa (\`PUT\`).

\* \*\*Request Headers:\*\* \`X-User-Id: \<UUID\>\` (o JWT \`Authorization: Bearer \<token\>\`)  
\* \*\*Request Body:\*\*  
\`\`\`json  
{  
  "fileName": "goodreads\_library\_export.csv",  
  "fileSha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",  
  "fileSizeBytes": 145820,  
  "sourceFormat": "GOODREADS"  
}

\`\`\`

\* \*\*Validaciones de Entrada:\*\*  
\* \`fileSizeBytes\` debe ser menor o igual a \`5242880\` (5 MB).  
\* \`fileSha256\` debe coincidir con la expresión regular \`^\[a-fA-F0-9\]{64}\$\`.

\* \*\*Respuestas:\*\*  
\* \`201 Created\`: Trabajo creado y URL lista para recibir el \`PUT\` binario.  
\`\`\`json  
{  
  "jobId": "f47ac10b-58cc-4372-a567-0e02b2c3d479",  
  "uploadUrl": "https\://reading-wrapped-imports.s3.us-east-1.amazonaws.com/uploads/u123/f47ac10b.csv?X-Amz-Algorithm=...",  
  "s3Key": "uploads/u123/f47ac10b.csv",  
  "expiresInSeconds": 300,  
  "status": "PENDING"  
}

\`\`\`

\* \`409 Conflict\`: Si el lock \`import:lock:{userId}:{fileSha256}\` ya está activo en Redis, devuelve el \`jobId\` en curso para evitar reprocesamiento.

\#\#\# 2.2 \`GET /api/v1/imports/{jobId}/status\`

Consulta el progreso del procesamiento asíncrono.

\* \*\*Response (\`200 OK\`):\*\*  
\`\`\`json  
{  
  "jobId": "f47ac10b-58cc-4372-a567-0e02b2c3d479",  
  "status": "PARTIAL\_SUCCESS",  
  "totalRows": 412,  
  "processedRows": 410,  
  "failedRows": 2,  
  "progressPercentage": 100,  
  "errors": \[  
    {  
      "rowNumber": 84,  
      "rawIdentifier": "ISBN-CORRUPTO-99",  
      "reason": "Formato de fecha de lectura inválido: '2026/99/99'"  
    }  
  \],  
  "createdAt": "2026-11-14T22:10:00Z",  
  "completedAt": "2026-11-14T22:10:18Z"  
}

\`\`\`

\#\#\# 2.3 \`GET /api/v1/wrapped/{year}\` y \`GET /api/v1/wrapped/shared/{shareToken}\`

Devuelve el snapshot anual pre-calculado desde Redis (\`wrapped:{userId}:{year}\`) o desde la columna \`metrics\_payload\` en PostgreSQL si expiró el TTL de caché.

\* \*\*Response (\`200 OK\`):\*\*  
\`\`\`json  
{  
  "userId": "a1b2c3d4-e5f6-7890-1234-56789abcdef0",  
  "year": 2026,  
  "shareToken": "rw\_2026\_9f8e7d6c5b4a",  
  "summary": {  
    "totalBooks": 42,  
    "totalPages": 14850,  
    "averagePagesPerDay": 40.6,  
    "averageRatingGiven": 4.15,  
    "longestBook": {  
      "title": "El camino de los reyes",  
      "author": "Brandon Sanderson",  
      "pages": 1200,  
      "coverUrl": "https\://covers.openlibrary.org/b/isbn/9788466657662-L.jpg"  
    },  
    "shortestBook": {  
      "title": "La metamorfosis",  
      "author": "Franz Kafka",  
      "pages": 96,  
      "coverUrl": "https\://covers.openlibrary.org/b/isbn/9788420651361-L.jpg"  
    }  
  },  
  "seasonality": {  
    "topMonth": "JULY",  
    "booksPerMonth": \[3, 2, 4, 3, 5, 4, 7, 3, 2, 3, 4, 2\],  
    "longestStreakMonths": 12  
  },  
  "preferences": {  
    "topGenres": \[  
      { "genre": "Science Fiction", "count": 16, "percentage": 38.1 },  
      { "genre": "Fantasy", "count": 12, "percentage": 28.5 },  
      { "genre": "Non-Fiction", "count": 8, "percentage": 19.0 }  
    \],  
    "topAuthors": \[  
      { "author": "Isaac Asimov", "booksRead": 5, "totalPages": 1620 },  
      { "author": "Ursula K. Le Guin", "booksRead": 4, "totalPages": 1150 }  
    \]  
  },  
  "archetype": {  
    "code": "SCI\_FI\_MARATHONER",  
    "title": "Explorador Intergaláctico de Tochos",  
    "description": "Leíste más de 350 páginas promedio por libro con un dominio absoluto de la Ciencia Ficción."  
  }  
}

\`\`\`

\---

\#\# 3\. Especificación de Componentes del Backend (Java 21 \+ Spring Boot 3\)

\#\#\# 3.1 Máquina de Estados del Trabajo de Importación (\`ImportJobStatus\`)

\`\`\`text  
\[ PENDING \] \---\> (S3 dispara evento a SQS y Worker toma el mensaje)  
     \|  
     v  
\[ PROCESSING \]  
     \|  
     \+---\> (processed\_rows \> 0 AND failed\_rows \== 0\) \---------\> \[ COMPLETED \]  
     \|  
     \+---\> (processed\_rows \> 0 AND failed\_rows \> 0\) \----------\> \[ PARTIAL\_SUCCESS \]  
     \|  
     \+---\> (Excepción fatal de formato o 100% filas fallidas) \-\> \[ FAILED \]

\`\`\`

\#\#\# 3.2 Algoritmo del Worker (\`@SqsListener\`) y Streaming CSV

1\. \*\*Recepción del Evento:\*\* El listener recibe la notificación \`S3EventNotification\` desde la cola \`reading-imports-queue\`.  
2\. \*\*Adquisición de Lock:\*\* Ejecuta \`redisTemplate.opsForValue().setIfAbsent("import:lock:" \+ userId \+ ":" \+ sha256, jobId, Duration.ofMinutes(10))\`. Si devuelve \`false\`, confirma (\`ACK\`) el mensaje y termina sin reprocesar.  
3\. \*\*Descarga por Streaming:\*\* Abre un \`ResponseInputStream\<GetObjectResponse\>\` directamente desde S3 hacia un \`CSVParser\` de Apache Commons CSV. \*\*Prohibido cargar el archivo completo en memoria con \`readAllBytes()\` o \`readAllLines()\*\*\`.  
4\. \*\*Filtro de Lecturas:\*\* Solo se procesan filas cuyo campo \`Exclusive Shelf\` (Goodreads) o \`Read Status\` (StoryGraph) sea equivalente a \`read\` y posean \`Date Read\` válida.  
5\. \*\*Limpieza de ISBN:\*\* Los CSV de Goodreads exportan los ISBN con el formato \`="9780441172719"\`. El parser debe limpiar caracteres no numéricos (\`replaceAll("\[^0-9X\]", "")\`) antes de consultar Redis o PostgreSQL.

\#\#\# 3.3 Configuración Exacta de Resilience4j (\`application.yml\`)

\`\`\`yaml  
spring:  
  threads:  
    virtual:  
      enabled: true \# Habilita Virtual Threads en Java 21 para I/O bloqueante

resilience4j:  
  ratelimiter:  
    instances:  
      openLibraryApi:  
        limitForPeriod: 5  
        limitRefreshPeriod: 1s  
        timeoutDuration: 3s  
  retry:  
    instances:  
      openLibraryApi:  
        maxAttempts: 3  
        waitDuration: 1s  
        enableExponentialBackoff: true  
        exponentialBackoffMultiplier: 2  
        enableRandomizedWait: true  
        randomizedWaitFactor: 0.5  
        retryExceptions:  
          \- org.springframework.web.client.HttpServerErrorException  
          \- org.springframework.web.client.ResourceAccessException  
  circuitbreaker:  
    instances:  
      openLibraryApi:  
        slidingWindowType: COUNT\_BASED  
        slidingWindowSize: 20  
        minimumNumberOfCalls: 10  
        failureRateThreshold: 50  
        waitDurationInOpenState: 30s  
        permittedNumberOfCallsInHalfOpenState: 3

\`\`\`

\#\#\# 3.4 Reglas Determinísticas de Cálculo del Arquetipo Lector (\`AnalyticsService\`)

Al finalizar el Upsert de las filas del CSV, el motor evalúa en orden de prioridad las métricas del año para asignar el arquetipo:

\| Orden \| Código \| Condición Lógica \| Título Asignado \|  
\| \--- \| \--- \| \--- \| \--- \|  
\| 1 \| \`TOME\_DEVOURER\` \| \`totalPages / totalBooks \>= 500\` y \`totalBooks \>= 10\` \| Devorador de Tochos Épicos \|  
\| 2 \| \`SPRINTER\_READER\` \| \`totalBooks \>= 50\` y \`totalPages / totalBooks \< 280\` \| Velocista Literario \|  
\| 3 \| \`GENRE\_SPECIALIST\` \| \`topGenre.percentage \>= 60.0\` \| Maestro Absoluto de \`{topGenre.name}\` \|  
\| 4 \| \`AUTHOR\_LOYALIST\` \| \`topAuthor.booksRead \>= 5\` \| Fan Incondicional de \`{topAuthor.name}\` \|  
\| 5 \| \`HARSH\_CRITIC\` \| \`averageRatingGiven \<= 2.8\` \| Crítico Implacable \|  
\| 6 \| \`ECLECTIC\_EXPLORER\` \| \*(Default si no cumple las anteriores)\* \| Explorador Ecléctico \|

\---

\#\# 4\. Especificación Técnica del Frontend (React \+ Vite PWA)

\#\#\# 4.1 Estructura de Carpetas del Frontend

\`\`\`text  
frontend/src/  
 ├── api/  
 │    └── wrappedClient.ts       \# Cliente HTTP (fetch/axios) hacia /api/v1 y PUT S3  
 ├── components/  
 │    ├── uploader/  
 │    │    ├── CsvDropzone.tsx   \# Selección de archivo y validación de extensión  
 │    │    └── ProgressBar.tsx   \# Polling de estado cada 2s con animación  
 │    └── stories/  
 │         ├── StoryDeck.tsx     \# Contenedor Framer Motion con avance por tap/swipe  
 │         ├── SlideSummary.tsx  \# Diapositiva 1: Total de libros y páginas  
 │         ├── SlideGenres.tsx   \# Diapositiva 2: Top géneros y autores  
 │         └── SlideArchetype.tsx\# Diapositiva 3: Tarjeta final \+ botón Compartir  
 ├── utils/  
 │    ├── fileHash.ts            \# Cálculo de SHA-256 nativo en navegador (Web Crypto API)  
 │    └── shareCard.ts           \# Captura DOM con html-to-image \+ navigator.share  
 ├── App.tsx  
 └── main.tsx

\`\`\`

\#\#\# 4.2 Cálculo de Hash SHA-256 en el Navegador (\`src/utils/fileHash.ts\`)

El frontend calcula la huella digital del archivo antes de invocar al backend sin instalar librerías pesadas:

\`\`\`typescript  
export async function computeFileSha256(file: File): Promise\<string\> {  
  const arrayBuffer \= await file.arrayBuffer();  
  const hashBuffer \= await crypto.subtle.digest('SHA-256', arrayBuffer);  
  const hashArray \= Array.from(new Uint8Array(hashBuffer));  
  return hashArray.map((b) \=\> b.toString(16).padStart(2, '0')).join('');  
}

\`\`\`

\#\#\# 4.3 Configuración de PWA y Proxy Local (\`frontend/vite.config.ts\`)

\`\`\`typescript  
import { defineConfig } from 'vite';  
import react from '@vitejs/plugin-react';  
import { VitePWA } from 'vite-plugin-pwa';

export default defineConfig({  
  plugins: \[  
    react(),  
    VitePWA({  
      registerType: 'autoUpdate',  
      manifest: {  
        name: 'Reading Wrapped',  
        short\_name: 'ReadWrapped',  
        description: 'Tu resumen anual de hábitos de lectura',  
        theme\_color: '\#0f172a',  
        background\_color: '\#0f172a',  
        display: 'standalone',  
        orientation: 'portrait',  
        icons: \[  
          { src: '/icon-192.png', sizes: '192x192', type: 'image/png' },  
          { src: '/icon-512.png', sizes: '512x512', type: 'image/png' }  
        \]  
      }  
    })  
  \],  
  server: {  
    port: 5173,  
    proxy: {  
      '/api': {  
        target: 'http\://localhost:8080',  
        changeOrigin: true  
      }  
    }  
  }  
});

\`\`\`

\---

\#\# 5\. Especificación de Base de Datos y Consultas Críticas

\#\#\# 5.1 Índices Adicionales de Rendimiento (PostgreSQL)

Además de las tablas base (\`import\_jobs\`, \`books\`, \`user\_reads\`, \`wrapped\_snapshots\`), el script de migración debe incluir:

\`\`\`sql  
\-- Acelera el cálculo del Wrapped anual por usuario y año de lectura  
CREATE INDEX idx\_user\_reads\_user\_date ON user\_reads (user\_id, date\_read);

\-- Acelera el job de re-enriquecimiento en background para libros cuando OpenLibrary estuvo caído  
CREATE INDEX idx\_books\_needs\_enrichment ON books (needs\_enrichment) WHERE needs\_enrichment \= TRUE;

\`\`\`

\---

\#\# 6\. Criterios de Aceptación y Pruebas (Definition of Done)

Para considerar la arquitectura correctamente implementada en cada fase, el sistema debe superar estas \*\*4 pruebas de estrés y resiliencia\*\*:

1\. \*\*Prueba de Memoria Constante (Claim Check \+ Streaming):\*\* Subir un CSV de 1.000 libros con el contenedor de Spring Boot limitado a \`-Xmx256m\` de RAM sin que se produzca \`OutOfMemoryError\`.  
2\. \*\*Prueba de Idempotencia Doble:\*\* Ejecutar dos peticiones concurrentes con el mismo CSV y luego re-subir el archivo modificado con 2 libros nuevos; la tabla \`user\_reads\` debe contener exactamente \`N \+ 2\` registros sin duplicados.  
3\. \*\*Prueba de Caída de Terceros (Circuit Breaker):\*\* Bloquear el acceso de red hacia \`openlibrary.org\` (o simular respuestas HTTP \`503\` con WireMock); tras 10 llamadas fallidas, el circuito debe abrirse (\`OPEN\`), completar la importación en menos de 3 segundos usando el \*Fallback\* y marcar \`needs\_enrichment \= true\`.  
4\. \*\*Prueba de Envenenamiento de Cola (DLQ):\*\* Enviar un evento corrupto a \`reading-imports-queue\`; tras 3 intentos fallidos, el mensaje debe desaparecer de la cola principal y alojarse en \`reading-imports-dlq\`.

\#\# 7\. Módulo de Catálogo Comunitario (Alta Manual de Libros estilo StoryGraph)

Permite a los usuarios buscar libros en el catálogo local y, en caso de no existir, dar de alta un nuevo libro con su portada, metadatos básicos y registro de lectura opcional.

\#\#\# 7.1 Actualización del Esquema de Base de Datos (\`books\`)  
Se agregan las columnas de descripción, origen del dato y usuario creador a la tabla \`books\`:

\`\`\`sql  
ALTER TABLE books  
    ADD COLUMN description TEXT,  
    ADD COLUMN source VARCHAR(20) NOT NULL DEFAULT 'OPEN\_LIBRARY', \-- 'OPEN\_LIBRARY' \| 'COMMUNITY' \| 'CSV\_FALLBACK'  
    ADD COLUMN created\_by\_user\_id UUID,  
    ADD COLUMN created\_at TIMESTAMP NOT NULL DEFAULT CURRENT\_TIMESTAMP;

\-- Índice trigram/texto para búsqueda rápida por título o autor en la barra de búsqueda  
CREATE INDEX idx\_books\_title\_author ON books (LOWER(title), LOWER(author));

**1\. Identidad de Usuario sin fricción (Auth vs. Sesión Anónima)**

* **El problema:** En las tablas pusimos user\_id (UUID), pero si obligas al usuario a crearse una cuenta con email, contraseña y verificación antes de subir su CSV, el 80% abandona la app (nadie quiere registrarse solo para ver un "Wrapped" una vez al año).  
    
* **La decisión recomendada para el MVP:** Usar **Sesiones Anónimas firmadas (Guest UUID / JWT sin registro)** o **Login con 1 clic (Google OAuth2 / AWS Cognito)**. El frontend genera o recibe un token de sesión al abrir la PWA, sube el CSV asociado a ese user\_id temporal y obtiene su share\_token permanente. Si más adelante quiere guardar su historial entre dispositivos, vincula su cuenta de Google.


**2\. Cómo sabe el Worker a qué** job\_id **y** user\_id **pertenece el archivo que entró a S3**

* **El problema técnico:** Cuando S3 dispara automáticamente el evento s3:ObjectCreated hacia la cola SQS, el JSON que envía Amazon **solo trae el nombre del bucket y la ruta del archivo (**s3Key**)**, no sabe nada de tus tablas de PostgreSQL.  
    
* **La decisión:** Codificar los identificadores directamente en la estructura de la ruta (s3Key) o en los metadatos de S3 al crear la *Presigned URL*:  
  

  * Formato estricto de s3Key: uploads/{userId}/{jobId}.csv (ejemplo: uploads/a1b2.../f47a....csv).  
      
  * Así, apenas el @SqsListener recibe el evento de S3, extrae el userId y el jobId haciendo un simple .split("/") sobre la ruta sin hacer consultas extra.  
    

**3\. Qué pasa con los libros SIN ISBN en el CSV de Goodreads**

* **El problema de datos reales:** Si abres un export real de Goodreads, verás que entre el **15% y el 25% de los libros antiguos, ediciones en español o libros de Kindle tienen la columna** ISBN13 **vacía**. Si tu tabla books exige isbn13 UNIQUE NOT NULL, todas esas filas van a fallar.  
    
* **La decisión:** Si el CSV no trae ISBN13, el parser genera un **identificador sintético determinístico** combinando el Book Id de Goodreads o un hash normalizado de Autor \+ Título (ej. SYNTH-9f8e7d6c5b4a). De esa forma, la clave única nunca es nula y la idempotencia sigue funcionando al 100%.

**4\. Migraciones de Base de Datos (Flyway)**

* **El problema:** El archivo init-db.sql en Docker sirve solo la primera vez que creas el contenedor local, pero en AWS RDS o cuando quieras agregar una columna en la semana 3, no puedes borrar la base de datos.  
    
* **La decisión:** Agregar **Flyway** (spring-boot-starter-flyway / flyway-database-postgresql) en tu proyecto Spring Boot. Guardas el SQL en src/main/resources/db/migration/V1\_\_initial\_schema.sql y Spring Boot versiona y actualiza las tablas automáticamente al arrancar en cualquier entorno (local o AWS).


**5\. Cómo lidiar con las diferencias entre CSVs (Patrón Strategy)**

* **El problema:** Goodreads usa columnas como Exclusive Shelf y fechas YYYY/MM/DD, mientras que StoryGraph usa Read Status y fechas YYYY-MM-DD.  
    
* **La decisión:** En el paquete ingestion, definir una interfaz CsvFormatParser con dos implementaciones (GoodreadsCsvParser y StoryGraphCsvParser). El Worker elige cuál usar según la cabecera de la primera línea del archivo (Patrón *Strategy*).


Agregar el alta manual de libros al estilo StoryGraph convierte a tu plataforma en un \*\*catálogo vivo impulsado por la comunidad (\*User-Generated Content\*)\*\* y te permite reutilizar la misma infraestructura de \*\*S3 \+ CloudFront \+ Redis\*\* que ya diseñamos, sin gastar un dólar extra.

A continuación tienes el diseño arquitectónico de esta funcionalidad y el bloque listo para sumar a tu especificación técnica (\`TECHNICAL\_SPEC.md\`).

\---

\#\#\# 1\. Cómo funciona la Arquitectura del Alta Manual de Libros

El desafío principal aquí es \*\*cómo manejar la imagen de la portada\*\* que sube el usuario y \*\*cómo evitar que dos usuarios creen el mismo libro duplicado\*\*.

\`\`\`text  
\[ Usuario en la PWA (React) \]  
   \|  
   \|-- 1\. Comprime la portada en el navegador/celular a formato .webp (\< 150 KB)  
   \|-- 2\. Pide permiso: POST /api/v1/catalog/books/cover-upload-url  
   \|      \<-- Recibe Presigned URL hacia S3 (carpeta pública /covers/) \+ CDN URL  
   \|-- 3\. Hace PUT binario de la imagen directo a S3 (sin pasar por la RAM de Java)  
   \|-- 4\. Envía datos del libro: POST /api/v1/catalog/books (Título, Autor, ISBN, coverUrl...)  
   v  
\[ Backend Spring Boot (Módulo Catalog) \]  
   \|  
   \|-- A. Si el usuario no puso ISBN, genera un ISBN Sintético determinístico:  
   \|      SYNTH-{Primeros 14 chars del SHA256(lower(titulo) \+ "\|" \+ lower(autor))}  
   \|-- B. Ejecuta UPSERT en tabla \`books\` de PostgreSQL (evita duplicados)  
   \|-- C. Si viene con fecha de lectura ("Ya lo leí"), inserta en \`user\_reads\`  
   \|      y recalcula/invalida el caché del Wrapped anual en Redis.  
   \|-- D. Guarda el libro en Redis (\`book:isbn:{isbn13}\`) para que ya esté disponible  
          para cualquier otro usuario que lo busque o lo suba en un CSV futuro.

\`\`\`

\---

\#\#\# 2\. Decisiones Técnicas Clave (Nivel Arquitecto)

1\. \*\*Optimización de Imágenes en el Cliente (\*Client-Side Compression\*):\*\*  
\* Si un usuario saca una foto a la portada de su libro con el celular, la foto pesa entre 4 MB y 8 MB. Subir eso en crudo gasta almacenamiento en S3 y hace lentas las tarjetas del Wrapped.  
\* \*\*Solución:\*\* En React usas un \`\<canvas\>\` nativo (o \`browser-image-compression\`) para redimensionar la portada a máximo \`600x900 px\` en formato \*\*WebP\*\* (queda pesando \~60 KB) \*\*antes\*\* de subirla por \*Presigned URL\* a S3.

2\. \*\*Servir Portadas por CDN (CloudFront):\*\*  
\* Las portadas se guardan en un prefijo \`covers/{bookId}.webp\` dentro de S3 y se sirven a través del mismo \*\*Amazon CloudFront\*\* que ya tienes para el frontend. Así cargan instantáneamente en todo el mundo.

3\. \*\*Efecto Red en el Catálogo Global:\*\*  
\* Si el Usuario A agrega manualmente una edición indie argentina que no existe en OpenLibrary, queda guardada en tu tabla \`books\` con \`source \= 'COMMUNITY'\`. Cuando mañana el Usuario B suba su CSV de Goodreads que incluye ese mismo libro, \*\*tu Worker lo encontrará directamente en tu base de datos con portada y descripción\*\*, sin siquiera llamar a OpenLibrary.

\#\# 7\. Módulo de Catálogo Comunitario (Alta Manual de Libros estilo StoryGraph)

Permite a los usuarios buscar libros en el catálogo local y, en caso de no existir, dar de alta un nuevo libro con su portada, metadatos básicos y registro de lectura opcional.

\#\#\# 7.1 Actualización del Esquema de Base de Datos (\`books\`)  
Se agregan las columnas de descripción, origen del dato y usuario creador a la tabla \`books\`:

\`\`\`sql  
ALTER TABLE books  
    ADD COLUMN description TEXT,  
    ADD COLUMN source VARCHAR(20) NOT NULL DEFAULT 'OPEN\_LIBRARY', \-- 'OPEN\_LIBRARY' \| 'COMMUNITY' \| 'CSV\_FALLBACK'  
    ADD COLUMN created\_by\_user\_id UUID,  
    ADD COLUMN created\_at TIMESTAMP NOT NULL DEFAULT CURRENT\_TIMESTAMP;

\-- Índice trigram/texto para búsqueda rápida por título o autor en la barra de búsqueda  
CREATE INDEX idx\_books\_title\_author ON books (LOWER(title), LOWER(author));

\`\`\`

\#\#\# 7.2 Regla de Identificador Único (ISBN Opcional vs. Sintético)

Muchos libros independientes, fanzines o ediciones locales no poseen ISBN. Para mantener la restricción \`UNIQUE NOT NULL\` en la columna \`isbn13\` (ampliada a \`VARCHAR(20)\`):

\* \*\*Con ISBN:\*\* Se limpia de guiones y espacios; si es ISBN-10 se convierte automáticamente a ISBN-13.  
\* \*\*Sin ISBN:\*\* El backend calcula un identificador determinístico:  
\`SYNTH-\` \+ primeros 14 caracteres hexadecimales de \`SHA256(normalize(title) \+ "\|" \+ normalize(author))\`.  
Esto garantiza que si dos usuarios cargan a mano el mismo libro sin ISBN, el sistema reconozca que es el mismo libro y no cree duplicados.

\#\#\# 7.3 Contratos de API del Catálogo

\#\#\#\# A. \`GET /api/v1/catalog/books/search?q={query}\`

Busca primero en PostgreSQL/Redis para que el usuario verifique si el libro ya existe antes de crearlo.

\#\#\#\# B. \`POST /api/v1/catalog/books/cover-upload-url\`

Genera una Presigned URL de S3 restringida a imágenes para subir la portada optimizada.

\* \*\*Request Body:\*\*  
\`\`\`json  
{  
  "contentType": "image/webp",  
  "fileSizeBytes": 84500  
}

\`\`\`

\* \*\*Validaciones:\*\* \`contentType\` debe ser \`image/webp\`, \`image/jpeg\` o \`image/png\`. Tamaño máximo: \`1048576\` (1 MB).  
\* \*\*Response (\`201 Created\`):\*\*  
\`\`\`json  
{  
  "uploadUrl": "\[https\://reading-wrapped-assets.s3.us-east-1.amazonaws.com/covers/c9a8b7.webp?X-Amz-\](https\://reading-wrapped-assets.s3.us-east-1.amazonaws.com/covers/c9a8b7.webp?X-Amz-)...",  
  "publicCoverUrl": "\[https\://d111111abcdef8.cloudfront.net/covers/c9a8b7.webp\](https\://d111111abcdef8.cloudfront.net/covers/c9a8b7.webp)",  
  "expiresInSeconds": 300  
}

\`\`\`

\#\#\#\# C. \`POST /api/v1/catalog/books\`

Registra el libro en la base de datos global, actualiza la caché de Redis y, opcionalmente, lo suma al historial de lectura del usuario.

\* \*\*Request Body:\*\*  
\`\`\`json  
{  
  "isbn": "9789878433127",  
  "title": "Nuestra parte de noche",  
  "author": "Mariana Enriquez",  
  "description": "Un padre y un hijo atraviesan la Argentina en plena dictadura...",  
  "pageCount": 672,  
  "publishYear": 2019,  
  "genres": \["Horror", "Fiction"\],  
  "coverUrl": "\[https\://d111111abcdef8.cloudfront.net/covers/c9a8b7.webp\](https\://d111111abcdef8.cloudfront.net/covers/c9a8b7.webp)",  
  "markAsRead": {  
    "enabled": true,  
    "dateRead": "2026-08-15",  
    "userRating": 5  
  }  
}

\`\`\`

\* \*\*Comportamiento Transaccional (\`@Transactional\`):\*\*  
1\. Inserta en \`books\` con \`ON CONFLICT (isbn13) DO UPDATE\` completando únicamente los campos que estuvieran vacíos (\`COALESCE\`), protegiendo portadas o descripciones ya existentes.  
2\. Escribe el objeto en Redis bajo la clave \`book:isbn:{isbn13}\` con TTL de 30 días.  
3\. Si \`markAsRead.enabled \== true\`, ejecuta el Upsert en \`user\_reads\` y dispara de forma asíncrona (\`@Async\`) el recálculo del snapshot \`wrapped\_snapshots\` para ese año, invalidando la clave \`wrapped:{userId}:{year}\` en Redis.

