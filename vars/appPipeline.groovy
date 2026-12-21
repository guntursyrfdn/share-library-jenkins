def call(Map args = [:]) {
    pipeline {
        agent any
        parameters {
            choice(name: 'DEPLOY_ENV', choices: ['staging', 'prod'], description: 'Target environment')
        }
        triggers { githubPush() }
        stages {
            stage('Load Config') {
                steps {
                    script {
                        def cfg = envConfig(params.DEPLOY_ENV)
                        env.BRANCH   = cfg.branch
                        env.TAG      = "${cfg.tagPrefix}${env.BUILD_NUMBER}"
                        env.APPROVAL = cfg.approval.toString()
                    }
                }
            }
            stage('Checkout') {
                steps { git branch: env.BRANCH, url: args.repo }
            }
            stage('Build') {
                steps { sh "docker build -t ${args.image}:${env.TAG} ." }
            }
            stage('Push') {
                steps { dockerPush(args.image, env.TAG) }
            }
            stage('Approval') {
                when { expression { env.APPROVAL == 'true' } }
                steps { input message: "Deploy ${env.TAG} ke ${params.DEPLOY_ENV}?", ok: 'Deploy' }
            }
            stage('Deploy') {
                steps {
                    script { deployToServer(envConfig(params.DEPLOY_ENV), args.image, env.TAG) }
                }
            }
        }
        post {
            always {
                sh "docker rmi ${args.image}:${env.TAG} || true"
                sh 'docker logout || true'
            }
        }
    }
}
