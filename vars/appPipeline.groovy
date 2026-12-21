// vars/deployApp.groovy
def call(Map cfg = [:]) {

    ['gitUrl', 'branch', 'dockerImage', 'serverUser', 'serverIp',
     'containerName', 'portMapping'].each { key ->
        if (!cfg[key]) {
            error "deployApp: parameter '${key}' wajib diisi"
        }
    }

    def tag        = cfg.imageTag ?: 'latest'
    def dockerCred = cfg.dockerCredentialsId ?: 'dockerhub'
    def sshCred    = cfg.sshCredentialsId ?: 'server2-key'

    pipeline {
        agent any

        triggers { githubPush() }

        environment {
            IMAGE     = "${cfg.dockerImage}"
            TAG       = "${tag}"
            TARGET    = "${cfg.serverUser}@${cfg.serverIp}"
            APP_NAME  = "${cfg.containerName}"
            PORT_MAP  = "${cfg.portMapping}"
        }

        stages {
            stage('Checkout') {
                steps {
                    checkout([$class: 'GitSCM',
                        branches: [[name: cfg.branch]],
                        userRemoteConfigs: [[url: cfg.gitUrl,
                                             credentialsId: cfg.gitCredentialsId]]])
                }
            }

            stage('Build') {
                steps { sh 'docker build -t $IMAGE:prod-$BUILD_NUMBER .' }
            }

            stage('Push') {
                steps {
                    withCredentials([usernamePassword(credentialsId: dockerCred,
                            usernameVariable: 'DH_USER', passwordVariable: 'DH_TOKEN')]) {
                        sh '''
                            echo "$DH_TOKEN" | docker login -u "$DH_USER" --password-stdin
                            docker push $IMAGE:prod-$BUILD_NUMBER
                        '''
                    }
                }
            }

            stage('Approval') {
                when { expression { cfg.approval == true } }
                steps {
                    input message: "Deploy ${tag} ke ${cfg.containerName}?", ok: 'Deploy'
                }
            }

            stage('Deploy') {
                steps {
                    // compose.yaml dibuat dari parameter Jenkinsfile
                    writeFile file: 'compose.deploy.yaml', text: """services:
  app:
    image: "${cfg.dockerImage}:${tag}"
    container_name: "${cfg.containerName}"
    ports:
      - "${cfg.portMapping}"
    restart: unless-stopped
"""
                    withCredentials([file(credentialsId: sshCred, variable: 'KEY')]) {
                        sh '''
                            OPT="-i $KEY -o StrictHostKeyChecking=accept-new -o BatchMode=yes"
                            ssh $OPT $TARGET "mkdir -p $APP_NAME"
                            scp $OPT compose.deploy.yaml $TARGET:$APP_NAME/compose.yaml
                            ssh $OPT $TARGET "cd $APP_NAME &&
                                docker compose pull &&
                                docker compose up -d"
                        '''
                    }
                }
            }
        }

        post {
            success {
                script { notifyDiscord(cfg.discordWebhookUrl, 'BERHASIL') }
            }
            failure {
                script { notifyDiscord(cfg.discordWebhookUrl, 'GAGAL') }
            }
            always {
                sh 'docker rmi $IMAGE:$TAG || true'
                sh 'docker logout || true'
            }
        }
    }
}

// Kirim notifikasi; dilewati jika webhook kosong
def notifyDiscord(String url, String status) {
    if (!url) return

    withEnv(["WEBHOOK=${url}",
             "MSG=Deploy ${env.JOB_NAME} #${env.BUILD_NUMBER}: ${status}"]) {
        // set +x supaya URL webhook tidak tampil di log
        sh '''
            set +x
            curl -fsS -H "Content-Type: application/json" \
                 -d "{\\"content\\": \\"$MSG\\"}" "$WEBHOOK" || true
        '''
    }
}
