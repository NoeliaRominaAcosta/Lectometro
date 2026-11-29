En esta aplicación evitamos que se dupliquen libros en el catálogo global (books) y en las lecturas del usuario (user_reads) combinando 4 capas de defensa, tanto si el libro entra por un CSV como si alguien lo crea a mano
en el Catálogo Comunitario:                                                                                                                                                                                                   
──────
1. Identificador Único Determinístico: ISBN-13 o SYNTH-{hash}

El mayor problema al importar libros es que un mismo libro puede venir:

• Con formato sucio de Goodreads (="9780441172719").                                                                                                                                                                          
• Con un ISBN-10 viejo (0441172717) en lugar de ISBN-13 (9780441172719).                                                                                                                                                      
• Sin ningún ISBN (ediciones indie, libros viejos o de Kindle).

La clase src/main/java/com/lectometro/readingwrapped/catalog/IsbnResolver.java:15-97 unifica todo esto antes de tocar la base de datos:

1. Limpia basura: quita los =" " y deja solo dígitos.
2. Convierte ISBN-10 a ISBN-13: si un usuario sube el ISBN-10 de Dune (0441172717) y otro usuario sube el ISBN-13 (9780441172719), el sistema convierte el primero a 9780441172719 para que ambos apunten exactamente al mismo
   código.
3. Genera un ISBN Sintético determinístico (SYNTH-...) si no tiene ISBN:                                                                                                                                                      
   • Toma el título y el autor, los pasa a minúsculas, les quita tildes/acentos y espacios dobles ("  Nuestra PARTE de noche " + "Mariana Enríquez" → "nuestra parte de noche|mariana enriquez").                            
   • Le calcula el hash SHA-256 y arma SYNTH- + 14 caracteres hexadecimales.                                                                                                                                                 
   • Así, si dos personas distintas cargan el mismo libro sin ISBN (incluso con mayúsculas o tildes distintas), a ambos les da exactamente el mismo código SYNTH-....

──────
2. Búsqueda Previa en el Catálogo (En vivo y por Cache-Aside)

• Cuando el usuario quiere cargar un libro manual:                                                                                                                                                                            
El endpoint GET /api/v1/catalog/books/search?q=... (src/main/java/com/lectometro/readingwrapped/catalog/CatalogController.java:34-37 y src/main/java/com/lectometro/readingwrapped/catalog/BookJdbcRepository.java:64-76)     
permite al frontend buscar en vivo por título, autor o ISBN (usando el índice idx_books_title_author) para que el usuario seleccione el libro existente en vez de crearlo de nuevo.                                           
• Cuando el Worker procesa un CSV:                                                                                                                                                                                            
En src/main/java/com/lectometro/readingwrapped/catalog/CatalogService.java:75-91, antes de intentar crear o pedir el libro a OpenLibrary:                                                                                     
1. Primero se fija si book:isbn:{isbn13} ya existe en Redis (~1 ms). Si está, devuelve ese libro existente.                                                                                                               
2. Si no está en Redis, hace SELECT * FROM books WHERE isbn13 = ? en PostgreSQL. Si ya existe, lo devuelve y lo guarda en Redis.

──────
3. Restricción UNIQUE + ON CONFLICT DO UPDATE (Upsert) en PostgreSQL

¿Qué pasa si dos usuarios suben el mismo libro al mismo milisegundo, o alguien intenta dar de alta manualmente en POST /api/v1/catalog/books un libro que ya existía?

1. A nivel esquema SQL (src/main/resources/db/migration/V1__initial_schema.sql:26):                                                                                                                                           
   La columna isbn13 de la tabla books tiene la restricción UNIQUE:                                                                                                                                                              
   isbn13 VARCHAR(20) NOT NULL UNIQUE                                                                                                                                                                                          
   Es físicamente imposible que PostgreSQL guarde dos filas con el mismo isbn13 (o el mismo SYNTH-...).
2. A nivel query (Upsert con COALESCE) en src/main/java/com/lectometro/readingwrapped/catalog/BookJdbcRepository.java:101-129:                                                                                                
   En lugar de hacer un INSERT común que fallaría con error de clave duplicada, hacemos un Upsert inteligente:                                                                                                                   
   INSERT INTO books (id, isbn13, title, author, description, page_count, genres, cover_url, ...)                                                                                                                              
   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ...)                                                                                                                                                                                        
   ON CONFLICT (isbn13) DO UPDATE SET                                                                                                                                                                                          
   description = COALESCE(books.description, EXCLUDED.description),                                                                                                                                                        
   page_count  = COALESCE(books.page_count, EXCLUDED.page_count),                                                                                                                                                          
   cover_url   = COALESCE(books.cover_url, EXCLUDED.cover_url),                                                                                                                                                            
   ...                                                                                                                                                                                                                     
   RETURNING *

   • ¿Qué logra ese COALESCE? Si el libro ya existía en nuestra librería, no crea otro libro ni pisa los datos buenos que ya tenía (como la portada o la descripción); únicamente rellena los campos que estuvieran en NULL y
   devuelve el libro existente con su id original.

──────
4. Idempotencia en el Historial del Usuario (user_reads)

Además de no duplicar el libro en el catálogo general (books), también evitamos que un usuario se duplique a sí mismo la lectura de ese libro:

• En src/main/resources/db/migration/V1__initial_schema.sql:51 la tabla user_reads tiene una clave única compuesta:                                                                                                           
CONSTRAINT uk_user_book_date UNIQUE (user_id, book_id, date_read)

• Y tanto en el Worker (src/main/java/com/lectometro/readingwrapped/ingestion/ImportWorkerListener.java:257-261) como en el alta manual (src/main/java/com/lectometro/readingwrapped/catalog/CatalogService.java:207-212) se  
inserta con ON CONFLICT (user_id, book_id, date_read) DO UPDATE. Si el usuario sube el mismo CSV 10 veces, siempre tendrá 1 solo registro de esa lectura.                                                                     

1. ¿Cómo funciona la sintaxis ${VARIABLE:valor_por_defecto} en Spring Boot?

En src/main/resources/application.yml:71-76:

      security:                                                                                                                                                                                                                 
        jwt-secret: ${JWT_SECRET:reading-wrapped-default-hmac-sha256-secret-key-2026}                                                                                                                                           
      api:                                                                                                                                                                                                                      
        enabled: ${API_ENABLED:true}                                                                                                                                                                                            

• Lo que está a la izquierda de los : (JWT_SECRET y API_ENABLED) es el nombre de una variable de entorno del sistema operativo o contenedor Docker.                                                                           
• Lo que está a la derecha de los : es el valor de respaldo (fallback) para desarrollo local. Si no pasas ninguna variable de entorno al arrancar la app, Spring Boot usa ese valor por defecto para que la app no falle al   
levantar en tu PC.                                                                                                                                                                                                            
──────
2. ¿Qué es JWT_SECRET? ¿Es una credencial de AWS?

No es una credencial de AWS (no es un AWS_ACCESS_KEY_ID). Es una llave secreta propia de tu aplicación (una cadena aleatoria larga, de al menos 32 bytes / 256 bits) que usa tu backend en                                    
src/main/java/com/lectometro/readingwrapped/shared/UserContextResolver.java para firmar y verificar criptográficamente (HMAC-SHA256) los tokens de sesión de tus usuarios.

¿De dónde la vas a sacar?

1. En tu PC (Local / Docker Compose):                                                                                                                                                                                         
   • No necesitas hacer nada extra para probar: si no defines JWT_SECRET, usa el valor por defecto reading-wrapped-default-hmac-sha256-secret-key-2026 (o puedes generarte una cadena con openssl rand -hex 32 y ponerla en  
   el docker-compose.yml).
2. En Producción / Staging (AWS):                                                                                                                                                                                             
   • Nunca debes usar la llave por defecto que está escrita en el código, porque cualquiera que vea el repositorio podría falsificar tokens JWT.                                                                             
   • ¿Cómo se guarda en AWS? Tienes dos opciones estándar en AWS:                                                                                                                                                            
   • Opción A (AWS Systems Manager Parameter Store SecureString o AWS Secrets Manager): Creas el secreto en AWS (por ejemplo con Terraform: aws_ssm_parameter o aws_secretsmanager_secret con un random_password generado
   por Terraform) y en la definición de tu contenedor (ECS Task Definition o Kubernetes Secret) le dices a AWS que lo inyecte como la variable de entorno JWT_SECRET al arrancar el contenedor.                          
   • Opción B (Si más adelante usas AWS Cognito o Google OAuth2): En ese caso, en vez de una clave simétrica JWT_SECRET, AWS Cognito te da una URL pública (issuer-uri / jwks-uri) con llaves públicas RSA para verificar
   los tokens emitidos por Cognito.


──────
3. ¿Qué es API_ENABLED (y WORKER_ENABLED)?

Esto no es un secreto, es un interruptor de arquitectura (Feature/Role Toggle) para elegir cómo corre el contenedor:

Escenario                              │              API_ENABLED               │            WORKER_ENABLED             │ Qué hace el contenedor
────────────────────────────────────────┼────────────────────────────────────────┼───────────────────────────────────────┼────────────────────────────────────────────────────────────────────────────────────────────────────
Local (docker-compose)                 │             true (default)             │            true (default)             │ Un solo contenedor hace todo: atiende las peticiones HTTP de React y además escucha la cola SQS.
Contenedor api en AWS                  │                  true                  │                 false                 │ Solo expone los endpoints REST (/api/v1/...) detrás del Load Balancer. No consume mensajes de SQS.
Contenedor worker en AWS               │                 false                  │                 true                  │ No expone endpoints de negocio; solo escucha la cola SQS (reading-imports-queue) y procesa CSVs.

(Nota: También puedes lograr exactamente lo mismo pasando la variable de entorno SPRING_PROFILES_ACTIVE=api o SPRING_PROFILES_ACTIVE=worker, porque ya dejamos ambos perfiles configurados al final de                        
src/main/resources/application.yml:130-149).                                                                                                                                                                                  
──────
4. ¿Qué otros Secrets hay en el proyecto y cómo se manejan en AWS?

Si miras todo tu src/main/resources/application.yml, hay 3 tipos de secretos/credenciales distintos:

1. Credenciales de AWS (AWS_ACCESS_KEY_ID y AWS_SECRET_KEY):                                                                                                                                                                  
   • En Local, valen test / test porque apuntan a LocalStack (http://localhost:4566).                                                                                                                                        
   • En AWS Real, NO se usan access keys ni secrets. Como dice la Sección 8.2 de BACKEND_SPEC.md, en AWS al contenedor de ECS/EKS se le asigna un IAM Role (Task Role) con permisos s3:GetObject, s3:PutObject y sqs:*.      
   • Detalle a tener en cuenta en código: En src/main/java/com/lectometro/readingwrapped/shared/AwsConfig.java:21-43, accessKey y secretKey tienen :test como valor por defecto (@Value("${spring.cloud.aws.credentials.     
   access-key:test}")). Eso significa que si en AWS no pasas variables vacías (AWS_ACCESS_KEY_ID=""), va a usar "test" en vez de usar el IAM Role automático (DefaultCredentialsProvider).
2. Contraseña de PostgreSQL (SPRING_DATASOURCE_PASSWORD):                                                                                                                                                                     
   • En Local (docker-compose.yml), vale secreto.                                                                                                                                                                            
   • En AWS (RDS), la genera Terraform al crear la instancia RDS y se inyecta al contenedor desde AWS Secrets Manager / SSM Parameter Store.
3. Firma de Sesión (JWT_SECRET):                                                                                                                                                                                              
   • Además de verificar el token cuando llega, si quieres que el backend le emita un token firmado al navegador la primera vez que entra un usuario anónimo (para que el frontend no mande un simple UUID sin firmar), haría
   falta un pequeño endpoint (por ejemplo POST /api/v1/auth/guest-session) que llame a UserContextResolver.createSignedGuestSession(...) o createSignedJwt(...) y se lo devuelva al frontend.                                
                               