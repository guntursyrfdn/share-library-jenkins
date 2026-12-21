def call(Map cfg = [:]) {

    // Validasi parameter wajib
    ['gitUrl', 'branch', 'dockerImage', 'serverUser',
     'serverIp', 'containerName', 'portMapping'].each { key ->

        if (!cfg[key]) {
            error "deployApp: parameter '${key}' wajib diisi"
        }
    }

    // Environment deployment
    def deployEnv = cfg.deployEnv ?: 'staging'

    if (!(deployEnv in ['staging', 'prod'])) {
        error "deployApp: deployEnv harus staging atau prod"
    }

    // Image tag otomatis berdasarkan environment
    def tag = cfg.imageTag ?: "${deployEnv}-${env.BUILD_NUMBER}"

    def dockerCred = cfg.dockerCredentialsId ?: 'dockerhub'
    def sshCred = cfg.sshCredentialsId ?: 'server2-key'

    pipeline {
        agent any

        triggers {
            githubPush()
        }

        environment {
            IMAGE = "${cfg.dockerImage}"
            TAG = "${tag}"

            TARGET = "${cfg.serverUser}@${cfg.serverIp}"
            APP_NAME = "${cfg.containerName}"
            PORT_MAP = "${cfg.portMapping}"

            DEPLOY_ENV = "${deployEnv}"
        }

        stages {

            stage('Checkout') {
                steps {
                    script {
                        def remoteConfig = [
                            url: cfg.gitUrl
                        ]

                        if (cfg.gitCredentialsId) {
                            remoteConfig.credentialsId =
                                cfg.gitCredentialsId
                        }

                        checkout([
                            $class: 'GitSCM',
                            branches: [[name: cfg.branch]],
                            userRemoteConfigs: [remoteConfig]
                        ])
                    }
                }
            }

            stage('Build') {
                steps {
                    echo "Building ${IMAGE}:${TAG}"

                    sh '''
                        docker build -t $IMAGE:$TAG .
                    '''
                }
            }

            stage('Push') {
                steps {
                    withCredentials([
                        usernamePassword(
                            credentialsId: dockerCred,
                            usernameVariable: 'DH_USER',
                            passwordVariable: 'DH_TOKEN'
                        )
                    ]) {
                        sh '''
                            echo "$DH_TOKEN" | docker login \
                                -u "$DH_USER" --password-stdin

                            docker push $IMAGE:$TAG
                        '''
                    }
                }
            }

            stage('Approval') {
                when {
                    expression {
                        deployEnv == 'prod' || cfg.approval == true
                    }
                }

                steps {
                    input(
                        message: "Deploy ${IMAGE}:${TAG} ke ${DEPLOY_ENV}?",
                        ok: 'Deploy'
                    )
                }
            }

            stage('Deploy') {
                steps {
                    script {
                        // Generate Docker Compose
                        writeFile(
                            file: 'compose.deploy.yaml',
                            text: """services:
  app:
    image: "${cfg.dockerImage}:${tag}"
    container_name: "${cfg.containerName}"
    ports:
      - "${cfg.portMapping}"
    restart: unless-stopped
"""
                        )
                    }

                    withCredentials([
                        file(
                            credentialsId: sshCred,
                            variable: 'KEY'
                        )
                    ]) {
                        sh '''
                            OPT="-i $KEY \
                            -o StrictHostKeyChecking=accept-new \
                            -o BatchMode=yes"

                            ssh $OPT $TARGET \
                                "mkdir -p $APP_NAME"

                            scp $OPT compose.deploy.yaml \
                                $TARGET:$APP_NAME/compose.yaml

                            ssh $OPT $TARGET "
                                cd $APP_NAME &&
                                docker compose pull &&
                                docker compose up -d
                            "
                        '''
                    }
                }
            }
        }

        post {
            success {
                script {
                    notifyDiscord(
                        cfg.discordWebhookUrl,
                        "BERHASIL - ${DEPLOY_ENV} - ${IMAGE}:${TAG}"
                    )
                }
            }

            failure {
                script {
                    notifyDiscord(
                        cfg.discordWebhookUrl,
                        "GAGAL - ${DEPLOY_ENV} - ${IMAGE}:${TAG}"
                    )
                }
            }

            always {
                sh '''
                    docker rmi $IMAGE:$TAG || true
                    docker logout || true
                '''

                cleanWs()
            }
        }
    }
}

// Discord Notification
def notifyDiscord(String url, String status) {

    if (!url) return

    withEnv([
        "WEBHOOK=${url}",
        "MSG=Deploy ${env.JOB_NAME} #${env.BUILD_NUMBER}: ${status}"
    ]) {
        sh '''
            set +x

            curl -fsS \
                -H "Content-Type: application/json" \
                -d "$(printf '%s' "$MSG" | python3 -c \
                    'import json,sys; print(json.dumps({"content":sys.stdin.read()}))')" \
                "$WEBHOOK" || true
        '''
    }
}
